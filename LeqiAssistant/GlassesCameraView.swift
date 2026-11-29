import Combine
import CryptoKit
import Network
import RGCxrClient
import SwiftUI

struct GlassesCameraView: View {
    @StateObject private var preview = GlassesCameraPreview()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        VStack(spacing: 16) {
            GeometryReader { layout in
                ZStack {
                    Color.black
                    if let frame = preview.frame {
                        Image(uiImage: frame)
                            .resizable()
                            .scaledToFit()
                            .accessibilityLabel("眼镜摄像头画面")
                    } else {
                        VStack(spacing: 12) {
                            if preview.running { ProgressView().tint(.white) }
                            else { Image(systemName: "video").font(.title) }
                            Text(preview.running ? "等待眼镜画面" : "眼镜实时取景")
                                .font(.callout)
                        }
                        .foregroundStyle(.white)
                    }
                }
                .frame(width: layout.size.width, height: layout.size.height)
                .clipShape(RoundedRectangle(cornerRadius: 16))
            }
            Text(preview.status)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            Button {
                if preview.running { preview.stop() }
                else { preview.start() }
            } label: {
                Label(preview.running ? "停止预览" : "开始预览",
                      systemImage: preview.running ? "stop.fill" : "play.fill")
                    .frame(maxWidth: .infinity, minHeight: 34)
            }
            .buttonStyle(.borderedProminent)
        }
        .padding()
        .navigationTitle("眼镜实时取景")
        .navigationBarTitleDisplayMode(.inline)
        .onDisappear { preview.stop() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { preview.stop() }
        }
    }
}

@MainActor
private final class GlassesCameraPreview: ObservableObject {
    @Published private(set) var frame: UIImage?
    @Published private(set) var running = false
    @Published private(set) var status = "请让 iPhone 和眼镜连同一 Wi-Fi。首次预览需在眼镜上允许相机。"

    private var requestID: String?
    private var listener: NWListener?
    private var receiver: NWConnection?
    private var control: Task<Void, Never>?
    private var watchdog: Task<Void, Never>?
    private var subscriptions = Set<AnyCancellable>()
    private var lastFrameAt: ContinuousClock.Instant?
    private let frames = DispatchQueue(label: "leqi.camera.frames", qos: .userInitiated)

    func start() {
        guard !running else { return }
        guard let host = NativePhotoParallelTest.wifiAddress() else {
            status = "请先将 iPhone 和眼镜连接同一 Wi-Fi。"
            return
        }
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        requestID = id
        running = true
        status = "正在连接眼镜…"
        control = Task { [weak self] in
            guard let self else { return }
            do {
                let connected = try await GlassesSDK.waitUntilConnected()
                guard requestID == id else { return }
                guard connected else { stop("眼镜未连接或未授权。"); return }
                try listen(id: id, host: host)
            } catch {
                if requestID == id { stop("手机无法启动本地接收，请检查本地网络权限。") }
            }
        }
    }

    func stop(_ message: String = "预览已停止。") {
        guard let id = requestID else { return }
        requestID = nil
        running = false
        frame = nil
        lastFrameAt = nil
        control?.cancel()
        control = nil
        watchdog?.cancel()
        watchdog = nil
        subscriptions.removeAll()
        receiver?.cancel()
        receiver = nil
        listener?.cancel()
        listener = nil
        CxrClient.shared.sendCustomCmd(cmd: "rk_custom_client", payload: Data("CAMERA_LIVE_STOP:\(id)".utf8))
        status = message
    }

    private func listen(id: String, host: String) throws {
        let key = SymmetricKey(size: .bits256)
        let socket = try NWListener(using: .tcp, on: .any)
        listener = socket
        let client = CxrClient.shared
        client.setNotifyEventListenCmds(["rk_custom_key", RGCxrCmd.Schedule.rawValue])
        client.notifyEventPublisher.receive(on: DispatchQueue.main).sink { [weak self] event in
            for bytes in [event.payload, event.payloadEx].compactMap({ $0 }) {
                if let message = String(data: bytes, encoding: .utf8) { self?.handle(message, id: id) }
            }
        }.store(in: &subscriptions)
        RGCxrClientBLE.shared.notifyPublisher.receive(on: DispatchQueue.main).sink { [weak self] message in
            self?.handle(message, id: id)
        }.store(in: &subscriptions)
        RGCxrClientBLE.shared.connectionStatePublisher.receive(on: DispatchQueue.main).sink { [weak self] connected in
            if !connected, self?.requestID == id { self?.stop("眼镜蓝牙连接已断开。") }
        }.store(in: &subscriptions)

        socket.newConnectionHandler = { [weak self] incoming in
            MainActor.assumeIsolated {
                guard let self, self.requestID == id, self.receiver == nil else {
                    incoming.cancel()
                    return
                }
                self.receiver = incoming
                incoming.start(queue: self.frames)
                CameraFrameReader.receive(from: incoming, key: key, id: id) { [weak self] image in
                    Task { @MainActor in
                        guard let self, self.requestID == id, self.receiver === incoming else { return }
                        if let image {
                            if self.frame == nil {
                                self.listener?.cancel()
                                self.status = "正在预览 · 同一 Wi-Fi"
                            }
                            self.lastFrameAt = .now
                            self.frame = image
                        } else if self.frame == nil {
                            self.receiver = nil
                        } else {
                            self.stop("眼镜画面已断开，可重新开始。")
                        }
                    }
                }
            }
        }
        socket.stateUpdateHandler = { [weak self, weak socket] state in
            MainActor.assumeIsolated {
                guard let self, self.requestID == id else { return }
                switch state {
                case .ready:
                    guard let port = socket?.port else { return }
                    self.requestCamera(id: id, host: host, port: port, key: key)
                case .failed:
                    self.stop("无法监听 Wi-Fi，请检查 iPhone 本地网络权限。")
                default: break
                }
            }
        }
        socket.start(queue: .main)
        watchdog = Task { [weak self] in
            let started = ContinuousClock.now
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                guard !Task.isCancelled, let self, requestID == id else { return }
                if let lastFrameAt, lastFrameAt.duration(to: .now) > .seconds(5) {
                    stop("画面中断，请检查 Wi-Fi 或重新打开预览。")
                } else if lastFrameAt == nil, started.duration(to: .now) > .seconds(30) {
                    stop("未收到画面，请确认眼镜端已更新、已授权相机并连同一 Wi-Fi。")
                }
            }
        }
    }

    private func requestCamera(id: String, host: String, port: NWEndpoint.Port, key: SymmetricKey) {
        let client = CxrClient.shared
        let encoded = key.withUnsafeBytes { Data($0).base64EncodedString() }
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        let timestamp = Int64(Date().timeIntervalSince1970 * 1000)
        let command = Data("CAMERA_LIVE_START:\(id):\(host):\(port.rawValue):\(encoded):\(timestamp)".utf8)
        client.openApp(activityName: GlassesSDK.glassesActivity, url: "") { _ in }
        status = "正在启动眼镜相机，如有权限提示请在眼镜上允许。"
        control = Task { [weak self] in
            for _ in 0..<8 {
                try? await Task.sleep(for: .seconds(1.5))
                guard !Task.isCancelled, let self, requestID == id, frame == nil else { return }
                client.sendCustomCmd(cmd: "rk_custom_client", payload: command)
            }
        }
    }

    private func handle(_ message: String, id: String) {
        guard requestID == id, let range = message.range(of: "CAMERA_LIVE_ISSUE:\(id):") else { return }
        let reason = message[range.upperBound...].prefix { $0.isLetter || $0 == "_" }
        switch reason {
        case "permission": stop("相机权限未允许，请在眼镜设置中允许乐奇助手使用相机。")
        case "busy": stop("眼镜摄像头正被使用，请退出正在使用相机的功能后重试。")
        case "unsupported": stop("这台眼镜的摄像头不支持当前预览配置。")
        case "network": stop("眼镜未能连接 iPhone，请检查两台设备是否在同一 Wi-Fi。")
        case "closed": stop("眼镜已退出取景，预览结束。")
        default: stop("眼镜相机启动失败，请重试。")
        }
    }
}

private enum CameraFrameReader {
    static func receive(from connection: NWConnection, key: SymmetricKey, id: String,
                        deliver: @escaping (UIImage?) -> Void) {
        let authenticatedData = Data(("camera:" + id).utf8)
        func next() {
            connection.receive(minimumIncompleteLength: 4, maximumLength: 4) { header, _, _, error in
                guard error == nil, let header, header.count == 4 else { end(); return }
                let length = header.withUnsafeBytes { Int(UInt32(bigEndian: $0.loadUnaligned(as: UInt32.self))) }
                guard (32...1_048_576).contains(length) else { end(); return }
                connection.receive(minimumIncompleteLength: length, maximumLength: length) { packet, _, _, error in
                    guard error == nil, let packet, packet.count == length,
                          let box = try? AES.GCM.SealedBox(combined: packet),
                          let jpeg = try? AES.GCM.open(box, using: key, authenticating: authenticatedData),
                          jpeg.starts(with: [0xff, 0xd8]),
                          let image = UIImage(data: jpeg) else { end(); return }
                    deliver(image)
                    next()
                }
            }
        }
        func end() {
            connection.cancel()
            deliver(nil)
        }
        next()
    }
}
