import AVFoundation
import Combine
import OSLog
import SwiftUI

struct IntercomView: View {
    @AppStorage("intercom.invite") private var invite = ""
    @StateObject private var model = IntercomSession()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Form {
            Section("房间") {
                TextField("粘贴对讲房间链接", text: $invite)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.URL)
                    .disabled(model.joined)
                Button(model.joined ? "退出房间" : "加入房间") {
                    if model.joined { model.leave() }
                    else { model.join(invite) }
                }
                LabeledContent("状态", value: model.status)
                if model.joined { LabeledContent("在线设备", value: "\(model.peers)") }
                if let route = model.audioRoute {
                    LabeledContent("音频输出", value: route)
                }
            }
            Section {
                Label(model.transmitting ? "正在讲话，松开结束" : "按住讲话", systemImage: "mic.fill")
                    .font(.headline)
                    .frame(maxWidth: .infinity, minHeight: 74)
                    .foregroundStyle(model.canTalk ? Color.white : Color.secondary)
                    .background(model.canTalk ? Color.accentColor : Color.secondary.opacity(0.12),
                                in: RoundedRectangle(cornerRadius: 12))
                    .contentShape(Rectangle())
                    .gesture(DragGesture(minimumDistance: 0)
                        .onChanged { _ in model.press() }
                        .onEnded { _ in model.release() })
                    .accessibilityAddTraits(.isButton)
                    .accessibilityAction {
                        if model.transmitting { model.release() }
                        else { model.press() }
                    }
                Button(model.transmitting ? "轻点结束" : "轻点讲话") {
                    model.toggleTalk()
                }
                .disabled(!model.canTalk)
            } footer: {
                Text("两台设备加入同一房间后可以轮流讲话。")
            }
        }
        .navigationTitle("眼镜对讲机")
        .onDisappear { model.leave() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { model.leave() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { event in
            if event.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt == AVAudioSession.InterruptionType.began.rawValue {
                model.leave(message: "音频被打断，轻点重新加入。")
            }
        }
    }
}

@MainActor
private final class IntercomSession: ObservableObject {
    private let logger = Logger(subsystem: "party.xiaoyu.glasses.leqiassistant", category: "Intercom")
    @Published private(set) var status = "尚未连接"
    @Published private(set) var joined = false
    @Published private(set) var peers = 0
    @Published private(set) var transmitting = false
    @Published private(set) var audioRoute: String?
    @Published private var floor = "idle"

    private var socket: URLSessionWebSocketTask?
    private var receiver: Task<Void, Never>?
    private var engine: AVAudioEngine?
    private var player: AVAudioPlayerNode?
    private var audioFormat: AVAudioFormat?
    private var engineHasInput = false
    private var tapped = false
    private var held = false
    private var queued = 0
    private var playbackEpoch = 0

    var canTalk: Bool { joined && peers > 1 && floor != "other" }

    func join(_ invite: String) {
        let trimmed = invite.trimmingCharacters(in: .whitespacesAndNewlines)
        guard var address = URLComponents(string: trimmed), address.scheme == "wss", address.host != nil,
              address.user == nil, address.password == nil, address.query == nil,
              address.path == "/intercom", let room = address.fragment,
              room.range(of: "^[a-f0-9]{32}$", options: .regularExpression) != nil else {
            status = "房间链接无效"
            return
        }
        address.fragment = nil
        guard let url = address.url else { return }
        leave()
        status = "正在连接…"
        let task = URLSession.shared.webSocketTask(with: url)
        socket = task
        task.resume()
        sendControl("join", room: room)
        receiver = Task { [weak self] in
            do {
                while !Task.isCancelled {
                    let packet = try await task.receive()
                    guard let self, self.socket === task else { return }
                    self.receive(packet)
                }
            } catch {
                if self?.socket === task { self?.leave(message: "连接已断开，轻点重新加入。") }
            }
        }
    }

    func press() {
        guard canTalk, !held else { return }
        held = true
        status = "正在请求发言…"
        let current = socket
        Task {
            let allowed = await AVAudioApplication.requestRecordPermission()
            guard held, socket === current else { return }
            if allowed && canTalk { sendControl("take") }
            else {
                held = false
                if !allowed { status = "请在 iPhone 设置中允许麦克风。" }
            }
        }
    }

    func release() {
        guard held || transmitting else { return }
        held = false
        stopCapture()
        sendControl("release")
    }

    func toggleTalk() {
        if held || transmitting { release() }
        else { press() }
    }

    func leave(message: String = "尚未连接") {
        held = false
        stopCapture()
        receiver?.cancel()
        receiver = nil
        socket?.cancel(with: .normalClosure, reason: nil)
        socket = nil
        stopAudio()
        queued = 0
        joined = false
        peers = 0
        floor = "idle"
        audioRoute = nil
        status = message
    }

    private func sendControl(_ type: String, room: String? = nil) {
        var message = ["type": type]
        message["room"] = room
        guard let bytes = try? JSONSerialization.data(withJSONObject: message),
              let text = String(data: bytes, encoding: .utf8) else { return }
        socket?.send(.string(text)) { _ in }
    }

    private func receive(_ packet: URLSessionWebSocketTask.Message) {
        switch packet {
        case let .data(bytes):
            if floor == "other" { play(bytes) }
        case let .string(text):
            guard let bytes = text.data(using: .utf8),
                  let value = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any],
                  let type = value["type"] as? String else { return }
            if type == "busy" || type == "alone" {
                held = false
                status = type == "busy" ? "对方正在讲话" : "等待另一台设备加入"
                return
            }
            guard type == "state", let next = value["floor"] as? String, let count = value["peers"] as? Int else { return }
            joined = true
            peers = count
            let previous = floor
            floor = next
            if next == "self" {
                if !held { sendControl("release"); return }
                if previous != "self" {
                    do { try startCapture() }
                    catch {
                        logger.error("Capture failed: \(String(describing: error), privacy: .public)")
                        release()
                        status = "无法开启手机麦克风。"
                    }
                }
            } else {
                if previous == "self" { held = false; stopCapture() }
                if previous != "self" || status != "无法开启手机麦克风。" {
                    status = next == "other" ? "正在接收对方语音" : count > 1 ? "可以讲话" : "等待另一台设备加入"
                }
            }
        @unknown default: break
        }
    }

    private func stopAudio() {
        guard let engine else { return }
        playbackEpoch += 1
        player?.stop()
        engine.stop()
        self.engine = nil
        player = nil
        audioFormat = nil
        engineHasInput = false
        queued = 0
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func enableAudio(needsInput: Bool = false) throws {
        if engine != nil {
            if !needsInput || engineHasInput { return }
            stopAudio()
        }
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
        try session.setActive(true)
        let graph = AVAudioEngine()
        let node = AVAudioPlayerNode()
        let format = AVAudioFormat(standardFormatWithSampleRate: 16000, channels: 1)!
        graph.attach(node)
        graph.connect(node, to: graph.mainMixerNode, format: format)
        do {
            if needsInput, let microphone = session.availableInputs?.first(where: { $0.portType == .builtInMic }) {
                try session.setPreferredInput(microphone)
            }
            try session.overrideOutputAudioPort(.speaker)
            // Instantiate the input node before starting the engine. A receive-only
            // graph does not necessarily open the hardware input when a tap is added.
            if needsInput {
                let inputFormat = graph.inputNode.outputFormat(forBus: 0)
                guard inputFormat.sampleRate > 0, inputFormat.channelCount > 0 else {
                    throw CocoaError(.featureUnsupported)
                }
            }
            try graph.start()
        }
        catch {
            try? session.setActive(false, options: .notifyOthersOnDeactivation)
            throw error
        }
        node.play()
        engine = graph
        engineHasInput = needsInput
        player = node
        audioFormat = format
        let inputs = session.currentRoute.inputs.map { $0.portType.rawValue }.joined(separator: ",")
        let outputs = session.currentRoute.outputs.map { $0.portType.rawValue }.joined(separator: ",")
        logger.info("Audio route in=\(inputs, privacy: .public) out=\(outputs, privacy: .public)")
        audioRoute = session.currentRoute.outputs.contains { $0.portType == .builtInSpeaker }
            ? "iPhone 扬声器" : "手机扬声器未就绪"
    }

    private func startCapture() throws {
        try enableAudio(needsInput: true)
        guard let engine, let socket else { return }
        playbackEpoch += 1
        player?.stop()
        player?.play()
        queued = 0
        let input = engine.inputNode
        let format = input.outputFormat(forBus: 0)
        guard AVAudioSession.sharedInstance().currentRoute.inputs.contains(where: { $0.portType == .builtInMic }),
              format.sampleRate > 0, format.channelCount > 0,
              let encoder = IntercomPCM(inputFormat: format) else {
            throw CocoaError(.featureUnsupported)
        }
        let emit: @Sendable (Data) -> Void = { [weak self, weak socket] bytes in
            Task { @MainActor in
                guard let self, let socket, self.socket === socket, self.transmitting else { return }
                socket.send(.data(bytes)) { _ in }
            }
        }
        input.installTap(onBus: 0, bufferSize: 1536, format: format) { @Sendable buffer, _ in
            if let bytes = encoder.encode(buffer) { emit(bytes) }
        }
        tapped = true
        transmitting = true
        status = "正在发送你的声音"
    }

    private func stopCapture() {
        if tapped { engine?.inputNode.removeTap(onBus: 0); tapped = false }
        transmitting = false
    }

    private func play(_ bytes: Data) {
        guard bytes.count >= 2, bytes.count <= 16384, bytes.count.isMultiple(of: 2), queued < 9 else { return }
        do { try enableAudio() }
        catch {
            if status != "无法开启手机扬声器。" {
                logger.error("Playback failed: \(String(describing: error), privacy: .public)")
                status = "无法开启手机扬声器。"
            }
            return
        }
        guard let format = audioFormat, let player,
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(bytes.count / 2)),
              let channel = buffer.floatChannelData?[0] else { return }
        buffer.frameLength = buffer.frameCapacity
        bytes.withUnsafeBytes { raw in
            for i in 0..<Int(buffer.frameLength) {
                let sample = UInt16(raw[2*i]) | (UInt16(raw[2*i+1]) << 8)
                channel[i] = Float(Int16(bitPattern: sample)) / 32768
            }
        }
        let epoch = playbackEpoch
        queued += 1
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { @Sendable [weak self] _ in
            Task { @MainActor in
                if let self, self.playbackEpoch == epoch { self.queued = max(0, self.queued - 1) }
            }
        }
    }
}

nonisolated private final class IntercomPCM: @unchecked Sendable {
    private let converter: AVAudioConverter
    private let format: AVAudioFormat

    init?(inputFormat: AVAudioFormat) {
        guard let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000,
                                         channels: 1, interleaved: true),
              let converter = AVAudioConverter(from: inputFormat, to: format) else { return nil }
        self.format = format
        self.converter = converter
    }

    func encode(_ input: AVAudioPCMBuffer) -> Data? {
        let length = AVAudioFrameCount(ceil(Double(input.frameLength) * 16000 / input.format.sampleRate)) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: length) else { return nil }
        var used = false
        var error: NSError?
        let result = converter.convert(to: out, error: &error) { _, status in
            status.pointee = used ? .noDataNow : .haveData
            if used { return nil }
            used = true
            return input
        }
        guard result != .error, out.frameLength > 0, let samples = out.int16ChannelData?[0] else { return nil }
        return Data(bytes: samples, count: Int(out.frameLength) * MemoryLayout<Int16>.size)
    }
}
