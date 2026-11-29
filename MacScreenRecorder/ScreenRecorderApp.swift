import AppKit
import SwiftUI
import UniformTypeIdentifiers

@MainActor
final class RecorderModel: ObservableObject {
    enum Phase { case idle, checking, starting, recording, saving }
    @Published private(set) var phase = Phase.idle
    @Published private(set) var connected = false
    @Published private(set) var message = "等待检查 USB 连接。"
    @Published private(set) var saved: URL?

    private let recorder = USBRecorder(executable: Bundle.main.bundleURL
        .appendingPathComponent("Contents/Resources/adb"))
    private var active: USBRecorder.Recording?
    private var pendingSave: (USBRecorder.Recording, URL)?
    var working: Bool { phase != .idle || active != nil }

    func refresh() {
        guard !working else { return }
        phase = .checking
        Task {
            do {
                try await Task.detached { [recorder] in try recorder.checkConnection() }.value
                connected = true
                message = "USB 已连接。请打开眼镜里要录制的界面。"
            } catch {
                connected = false
                message = error.localizedDescription
            }
            phase = .idle
        }
    }

    func start() {
        guard connected, !working, pendingSave == nil else { return }
        let panel = NSSavePanel()
        panel.allowedContentTypes = [.mpeg4Movie]
        panel.nameFieldStringValue = "眼镜录屏-\(Date().formatted(.iso8601.year().month().day().time(includingFractionalSeconds: false).timeSeparator(.omitted))).mp4"
        panel.canCreateDirectories = true
        panel.prompt = "开始录制"
        guard panel.runModal() == .OK, let destination = panel.url else { return }

        let recording = USBRecorder.Recording()
        active = recording
        saved = nil
        phase = .starting
        message = "正在启动录屏…"
        let capture = Task.detached { [recorder] in try recorder.start(recording) }
        Task {
            for _ in 0..<10 {
                try? await Task.sleep(for: .milliseconds(200))
                guard phase == .starting else { break }
                if await Task.detached(operation: { [recorder] in recorder.isRunning(recording) }).value {
                    guard phase == .starting else { break }
                    phase = .recording
                    message = "录制中，最长 3 分钟。"
                    break
                }
            }
        }
        Task {
            do {
                try await capture.value
                active = nil
                await save(recording, to: destination)
            } catch {
                active = nil
                phase = .idle
                connected = false
                message = error.localizedDescription
                Task.detached { [recorder] in recorder.cleanUp(recording, includeVideo: false) }
            }
        }
    }

    func stop() {
        guard phase == .recording, let recording = active else { return }
        phase = .saving
        message = "正在停止录屏…"
        Task {
            do {
                try await Task.detached { [recorder] in try recorder.stop(recording) }.value
            } catch {
                guard active != nil, phase == .saving else { return }
                phase = .recording
                message = "未能停止，请检查 USB 连接后重试。"
            }
        }
    }

    func retrySave() {
        guard phase == .idle, let (recording, destination) = pendingSave else { return }
        phase = .saving
        Task { await save(recording, to: destination) }
    }

    private func save(_ recording: USBRecorder.Recording, to destination: URL) async {
        phase = .saving
        message = "正在将 MP4 保存到 Mac…"
        defer { phase = .idle }
        do {
            try await Task.detached { [recorder] in try await recorder.save(recording, to: destination) }.value
            saved = destination
            pendingSave = nil
            message = "已保存 \(destination.lastPathComponent)"
        } catch {
            pendingSave = (recording, destination)
            message = "保存失败，可重试。\(error.localizedDescription)"
        }
    }

    var canStart: Bool { connected && !working && pendingSave == nil }
    var canRetry: Bool { !working && pendingSave != nil }
}

@main
struct ScreenRecorderApp: App {
    @StateObject private var model = RecorderModel()

    var body: some Scene {
        WindowGroup {
            VStack(alignment: .leading, spacing: 18) {
                HStack {
                    Text("眼镜纯录屏").font(.title2.bold())
                    Spacer()
                    Text("v0.1.0").font(.caption.monospaced()).foregroundStyle(.secondary)
                }
                Text("通过 USB 录制眼镜显示的文字和界面，保存为静音 MP4。")
                    .foregroundStyle(.secondary)
                HStack(spacing: 12) {
                    Button("开始录制", action: model.start)
                        .buttonStyle(.borderedProminent)
                        .disabled(!model.canStart)
                    Button("停止并保存", action: model.stop)
                        .disabled(model.phase != .recording)
                    Spacer()
                    Button("检查连接", action: model.refresh)
                        .disabled(model.working)
                }
                Divider()
                Text(model.message).font(.callout).textSelection(.enabled)
                    .accessibilityIdentifier("recordingStatus")
                if model.canRetry {
                    Button("重试保存", action: model.retrySave)
                }
                if let saved = model.saved {
                    Button("在 Finder 中显示") { NSWorkspace.shared.activateFileViewerSelecting([saved]) }
                }
            }
            .padding(24)
            .frame(width: 485, alignment: .leading)
            .task { model.refresh() }
        }
        .windowResizability(.contentSize)
        .commands {
            CommandGroup(replacing: .newItem) {}
            CommandGroup(replacing: .appTermination) {
                Button("退出眼镜纯录屏") { NSApp.terminate(nil) }
                    .keyboardShortcut("q")
                    .disabled(model.working)
            }
        }
    }
}
