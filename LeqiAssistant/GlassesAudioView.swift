import AVFoundation
import AVKit
import Combine
import RGCxrClient
import SwiftUI

struct GlassesAudioView: View {
    @ObservedObject var connection: GlassesConnection
    @Environment(\.scenePhase) private var scenePhase
    @State private var outputs = AVAudioSession.sharedInstance().currentRoute.outputs
    @State private var settingsStatus = ""
    @State private var settingsRequest: String?
    @State private var sourcesRequest: String?
    @State private var sources: [String]?
    @State private var checkingSources = false
    @State private var pauseRequest: String?
    @State private var pauseStatus = ""
    @State private var routePicker = AudioRoutePickerAction()

    var body: some View {
        List {
            Section {
                if outputs.isEmpty {
                    LabeledContent("当前输出", value: "暂无音频输出")
                }
                ForEach(outputs, id: \.uid) { output in
                    LabeledContent {
                        Text(output.portName)
                    } label: {
                        Label("当前输出", systemImage: icon(for: output.portType))
                    }
                }
                Button(action: routePicker.present) {
                    HStack {
                        Label("切换 iPhone 音频输出", systemImage: "speaker.wave.2")
                        Spacer()
                        Image(systemName: "airplay.audio")
                            .foregroundStyle(.tint)
                    }
                    .frame(minHeight: 36)
                    .contentShape(Rectangle())
                }
                .background(alignment: .trailing) {
                    SystemAudioRoutePicker(action: routePicker)
                        .frame(width: 40, height: 40)
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                }
            } header: {
                Text("iPhone 播放音频")
            } footer: {
                Text("点「切换 iPhone 音频输出」打开系统播放设备列表。也可以在控制中心为正在播放的 App 切换输出。")
            }

            Section {
                LabeledContent("眼镜控制连接", value: connection.bluetoothConnected ? "已连接" : "未连接")
                if let sources, !sources.isEmpty {
                    ForEach(Array(sources.enumerated()), id: \.offset) { _, name in
                        LabeledContent("已连接的音频来源", value: name)
                    }
                } else {
                    LabeledContent("已连接的音频来源",
                                  value: checkingSources ? "正在读取…" : sources == nil ? "暂不可读" : "无")
                }
                Button(pauseRequest == nil ? "暂停眼镜当前音频" : "正在请求暂停…",
                       systemImage: "pause.circle", action: pauseCurrentBluetoothSource)
                    .disabled(pauseRequest != nil || !connection.bluetoothConnected)
                if !pauseStatus.isEmpty {
                    Text(pauseStatus).foregroundStyle(.secondary)
                }
                Button("刷新眼镜音频设备", systemImage: "arrow.clockwise", action: requestSources)
                    .disabled(checkingSources || !connection.bluetoothConnected)
                Button {
                    openGlassesBluetooth()
                } label: {
                    Label("打开眼镜蓝牙设置", systemImage: "gearshape")
                }
                .disabled(settingsRequest != nil)
                if !settingsStatus.isEmpty {
                    Text(settingsStatus).foregroundStyle(.secondary)
                }
            } header: {
                Text("眼镜蓝牙设备")
            } footer: {
                Text("从 iPhone 切到 MacBook 时，先暂停眼镜正在播的 iPhone 音频，再让已选中眼镜作为输出的 MacBook 开始播放。")
            }
        }
        .navigationTitle("蓝牙音频")
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification).receive(on: RunLoop.main)) { _ in
            refresh()
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.mediaServicesWereResetNotification).receive(on: RunLoop.main)) { _ in
            refresh()
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { refresh(); requestSources() }
        }
        .onChange(of: connection.bluetoothConnected) { _, connected in
            if connected { requestSources() }
            else { sources = nil; sourcesRequest = nil; checkingSources = false }
        }
        .onReceive(CxrClient.shared.notifyEventPublisher.receive(on: DispatchQueue.main)) { event in
            for bytes in [event.payload, event.payloadEx].compactMap({ $0 }) {
                if let message = String(data: bytes, encoding: .utf8) { handle(message) }
            }
        }
        .onReceive(RGCxrClientBLE.shared.notifyPublisher.receive(on: DispatchQueue.main), perform: handle)
        .onAppear { refresh(); requestSources() }
        .onDisappear {
            settingsRequest = nil
            pauseRequest = nil
            sourcesRequest = nil
            checkingSources = false
        }
    }

    private func refresh() {
        outputs = AVAudioSession.sharedInstance().currentRoute.outputs
    }

    private func icon(for port: AVAudioSession.Port) -> String {
        switch port {
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE, .headphones: "headphones"
        case .airPlay: "airplay.audio"
        default: "speaker.wave.2"
        }
    }

    private func requestSources() {
        guard GlassesSDK.isConnected, !checkingSources else { return }
        let id = requestID()
        sourcesRequest = id
        checkingSources = true
        let command = "AUDIO_BT_INFO:\(id)"
        subscribeAndSend(command)
        Task {
            try? await Task.sleep(for: .seconds(2))
            guard sourcesRequest == id else { return }
            if settingsRequest == nil {
                CxrClient.shared.openApp(activityName: GlassesSDK.glassesActivity, url: "") { _ in
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                        guard sourcesRequest == id else { return }
                        subscribeAndSend(command)
                    }
                }
            }
            try? await Task.sleep(for: .seconds(6))
            if sourcesRequest == id {
                sourcesRequest = nil
                checkingSources = false
                sources = nil
            }
        }
    }

    private func openGlassesBluetooth() {
        guard settingsRequest == nil else { return }
        guard GlassesSDK.isConnected else {
            settingsStatus = "请先连接并授权眼镜。"
            return
        }
        let id = requestID()
        settingsRequest = id
        settingsStatus = "正在打开眼镜的蓝牙设置…"
        CxrClient.shared.openApp(activityName: GlassesSDK.glassesActivity, url: "") { success in
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                guard settingsRequest == id else { return }
                if success {
                    subscribeAndSend("AUDIO_BLUETOOTH_SETTINGS:\(id)")
                } else {
                    settingsRequest = nil
                    settingsStatus = "无法打开眼镜配套，请检查连接和配套版本。"
                }
            }
        }
        Task {
            try? await Task.sleep(for: .seconds(10))
            if settingsRequest == id {
                settingsRequest = nil
                settingsStatus = "眼镜未确认已打开设置。也可从眼镜的系统菜单打开蓝牙。"
            }
        }
    }

    private func pauseCurrentBluetoothSource() {
        guard pauseRequest == nil, GlassesSDK.isConnected else { return }
        let id = requestID()
        pauseRequest = id
        pauseStatus = "正在联系眼镜…"
        let command = "AUDIO_BT_PAUSE:\(id)"
        subscribeAndSend(command)
        Task {
            try? await Task.sleep(for: .seconds(4))
            guard pauseRequest == id else { return }
            CxrClient.shared.openApp(activityName: GlassesSDK.glassesActivity, url: "") { _ in
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    guard pauseRequest == id else { return }
                    subscribeAndSend(command)
                }
            }
            try? await Task.sleep(for: .seconds(6))
            if pauseRequest == id {
                pauseRequest = nil
                pauseStatus = "眼镜未回报暂停结果。"
            }
        }
    }

    private func subscribeAndSend(_ message: String) {
        let client = CxrClient.shared
        client.setNotifyEventListenCmds(["rk_custom_key", RGCxrCmd.Schedule.rawValue])
        client.sendCustomCmd(cmd: "rk_custom_client", payload: Data(message.utf8))
    }

    private func requestID() -> String {
        UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }

    private func handle(_ message: String) {
        if let id = sourcesRequest, let marker = message.range(of: "AUDIO_BT_SOURCES:\(id):") {
            let raw = String(message[marker.upperBound...].prefix { $0.isASCII && ($0.isLetter || $0.isNumber || "-_=".contains($0)) })
            let encoded = raw.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            sources = Data(base64Encoded: encoded).flatMap { try? JSONDecoder().decode([String].self, from: $0) }
            sourcesRequest = nil
            checkingSources = false
        }
        if let id = pauseRequest, let marker = message.range(of: "AUDIO_BT_PAUSED:\(id):") {
            switch message[marker.upperBound...].prefix(while: { $0.isLetter || $0 == "_" }) {
            case "paused": pauseStatus = "眼镜当前音频已暂停。可在 MacBook 开始播放。"
            case "no_playback": pauseStatus = "眼镜当前没有正在播放的蓝牙音频。"
            case "unconfirmed": pauseStatus = "已请求暂停，眼镜还没有确认播放状态。"
            case "busy": pauseStatus = "上一条暂停操作仍在处理。"
            default: pauseStatus = "当前蓝牙音源无法通过眼镜暂停。"
            }
            pauseRequest = nil
        }
        if let id = settingsRequest, let marker = message.range(of: "AUDIO_BT_SETTINGS:\(id):") {
            settingsStatus = message[marker.upperBound...].hasPrefix("opened")
                ? "已打开眼镜系统蓝牙设置，请在眼镜上选择设备。"
                : "当前固件无法打开该页面，请从眼镜系统菜单进入蓝牙设置。"
            settingsRequest = nil
        }
    }
}

@MainActor
private final class AudioRoutePickerAction {
    weak var picker: AVRoutePickerView?

    func present() {
        if let picker, let button = routeButton(in: picker) {
            button.sendActions(for: .touchUpInside)
        }
    }

    private func routeButton(in view: UIView) -> UIButton? {
        if let button = view as? UIButton { return button }
        for subview in view.subviews {
            if let button = routeButton(in: subview) { return button }
        }
        return nil
    }
}

private struct SystemAudioRoutePicker: UIViewRepresentable {
    let action: AudioRoutePickerAction

    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.prioritizesVideoDevices = false
        picker.tintColor = .clear
        picker.activeTintColor = .clear
        action.picker = picker
        return picker
    }

    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {
        action.picker = uiView
    }
}
