import Combine
import SwiftUI

@MainActor
final class PhotoActions: ObservableObject {
    @Published private(set) var message = ""
    @Published private(set) var active = false
    @Published private(set) var screenshotSuccess: UUID?
    static let screenshotSuccessMessage = "眼镜截图已保存到 iPhone 相册"

    func syncAlbum() {
        perform("正在同步眼镜相册…") { try await ShortcutPhotoCapture.syncAlbum() }
    }

    func capture(transfer: Bool) {
        perform(transfer ? "正在准备拍照和传输…" : "正在准备拍照…") {
            if transfer { return try await ShortcutPhotoCapture.transfer(requestPermission: true) }
            return try await ShortcutPhotoCapture.native()
        }
    }

    func captureScreenshot() {
        perform("正在截取眼镜画面…") {
            switch try await ShortcutPhotoCapture.screenshot() {
            case .saved:
                self.showScreenshotSuccess()
                return Self.screenshotSuccessMessage
            case .failed(let message):
                return message
            }
        }
    }

    func openScreenshotSettings() {
        perform("正在打开眼镜截图设置…") { try await ShortcutPhotoCapture.openScreenshotSettings() }
    }

    private func showScreenshotSuccess() {
        let capture = UUID()
        screenshotSuccess = capture
        AccessibilityNotification.Announcement(Self.screenshotSuccessMessage).post()
        Task {
            try? await Task.sleep(for: .seconds(3))
            if screenshotSuccess == capture { screenshotSuccess = nil }
        }
    }

    private func perform(_ pending: String, action: @escaping () async throws -> String) {
        guard !active else { return }
        active = true
        screenshotSuccess = nil
        message = pending
        Task {
            defer { active = false }
            do {
                message = try await action()
            } catch {
                message = "眼镜操作已取消。"
            }
        }
    }
}

struct AssistantView: View {
    @ObservedObject var connection: GlassesConnection
    @ObservedObject var photo: PhotoActions
    @ObservedObject var timelapse: GlassesTimelapse
    @ObservedObject var recorder: GlassesRecorder
    @ObservedObject var organizer: GlassesOrganizer
    @ObservedObject var calendar: SystemCalendar

    var body: some View {
        NavigationStack {
            List {
                Section("眼镜连接") {
                    Label(connection.status, systemImage: "eyeglasses")
                        .accessibilityIdentifier("glassesStatus")
                    LabeledContent("蓝牙", value: connection.bluetoothConnected ? "已连接" : "未连接")
                    LabeledContent("Hi Rokid 授权", value: connection.authorized ? "已授权" : "未授权")
                    Button("连接 / 授权眼镜", action: connection.connectFromButton)
                        .disabled(timelapse.active)
                }
                Section {
                    NavigationLink {
                        GlassesAudioView(connection: connection)
                    } label: {
                        Label("蓝牙音频", systemImage: "headphones")
                    }
                    .disabled(recorder.active || timelapse.active)
                    NavigationLink {
                        KaraokePracticeView()
                    } label: {
                        Label("本地练唱", systemImage: "music.mic")
                    }
                    .disabled(recorder.active)
                    .accessibilityIdentifier("karaokePracticeLink")
                    NavigationLink {
                        IntercomView()
                    } label: {
                        Label("眼镜对讲机", systemImage: "waveform.circle")
                    }
                    .disabled(recorder.active || timelapse.active)
                }
                Section {
                    NavigationLink {
                        GlassesCameraView(connection: connection)
                    } label: {
                        Label("眼镜相机取景器", systemImage: "camera.viewfinder")
                    }
                    .disabled(photo.active || recorder.active || timelapse.active)
                    Button {
                        photo.capture(transfer: false)
                    } label: {
                        Label("原生拍照", systemImage: "camera")
                    }
                    .disabled(photo.active || recorder.active || timelapse.active)
                    Button {
                        photo.capture(transfer: true)
                    } label: {
                        Label("拍照并传到相册", systemImage: "photo.badge.arrow.down")
                    }
                    .disabled(photo.active || recorder.active || timelapse.active)
                    Button(action: photo.captureScreenshot) {
                        Label("眼镜截图并存到相册", systemImage: "viewfinder")
                    }
                    .disabled(photo.active || recorder.active || timelapse.active)
                    .accessibilityIdentifier("captureGlassesScreenshot")
                    Button(action: photo.openScreenshotSettings) {
                        Label("设置眼镜截图权限", systemImage: "gearshape")
                    }
                    .disabled(photo.active || recorder.active || timelapse.active)
                    Button(action: photo.syncAlbum) {
                        Label("同步眼镜相册", systemImage: "arrow.clockwise")
                    }
                    .disabled(photo.active || recorder.active || timelapse.active)
                    NavigationLink {
                        GlassesTimelapseView(timelapse: timelapse, photo: photo, recorder: recorder)
                    } label: {
                        Label("眼镜延时摄影", systemImage: "timelapse")
                        if timelapse.active { ProgressView() }
                    }
                    NavigationLink {
                        VideoPanoramaView()
                    } label: {
                        Label("从视频生成全景", systemImage: "pano")
                    }
                    NavigationLink {
                        GuidedPanoramaView()
                    } label: {
                        Label("球形全景 · 水平一圈", systemImage: "globe")
                    }
                    NavigationLink {
                        SlowMotionView()
                    } label: {
                        Label("从视频生成慢镜头", systemImage: "slowmo")
                    }
                    NavigationLink {
                        NightPhotoStackView()
                    } label: {
                        Label("夜景与星轨合成", systemImage: "moon.stars")
                    }
                    if !photo.message.isEmpty {
                        Text(photo.message)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("captureStatus")
                    }
                } header: {
                    Text("拍照")
                } footer: {
                    Text("原片传输和相册同步需要同一 Wi-Fi。相册同步需要更新眼镜端配套程序。眼镜截图需首次在眼镜授权，传图时请连接同一 Wi-Fi。")
                }
                Section("眼镜便签与日程") {
                    NavigationLink(value: OrganizerView.Kind.memos) {
                        Label("眼镜便签", systemImage: "note.text")
                    }
                    NavigationLink(value: OrganizerView.Kind.schedule) {
                        Label("眼镜日程", systemImage: "calendar")
                    }
                }
                Section("眼镜录音") {
                    Button {
                        if recorder.active { recorder.stop() }
                        else { recorder.start() }
                    } label: {
                        Label(recorder.active ? "停止并保存录音" : "开始录音",
                              systemImage: recorder.active ? "stop.circle" : "mic")
                    }
                    .disabled(photo.active || timelapse.active)
                    if !recorder.status.isEmpty {
                        Text(recorder.status).foregroundStyle(.secondary)
                    }
                    if let file = recorder.latestRecording {
                        ShareLink(item: file) { Label("分享最近的录音", systemImage: "square.and.arrow.up") }
                    }
                }
            }
            .overlay(alignment: .top) {
                if photo.screenshotSuccess != nil {
                    Label(PhotoActions.screenshotSuccessMessage, systemImage: "checkmark.circle.fill")
                        .font(.callout.weight(.semibold))
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                        .background(.regularMaterial, in: Capsule())
                        .padding(.horizontal, 12)
                        .padding(.top, 8)
                        .allowsHitTesting(false)
                        .accessibilityIdentifier("screenshotSavedBanner")
                }
            }
            .sensoryFeedback(trigger: photo.screenshotSuccess) { _, new in
                new == nil ? nil : .success
            }
            .navigationTitle("乐奇助手")
            .onChange(of: connection.bluetoothConnected) { _, connected in
                if !connected { timelapse.glassesDidDisconnect() }
            }
            .navigationDestination(for: OrganizerView.Kind.self) { kind in
                OrganizerView(kind: kind, organizer: organizer, calendar: calendar)
            }
            .navigationDestination(item: $organizer.destination) { kind in
                OrganizerView(kind: kind, organizer: organizer, calendar: calendar)
            }
        }
    }
}
