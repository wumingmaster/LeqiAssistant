import AVFoundation
import Combine
import SwiftUI
import UniformTypeIdentifiers

struct KaraokePracticeView: View {
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var practice = KaraokePractice()
    @State private var importing: Import?
    @State private var showImporter = false
    @State private var scrubbing = false
    @State private var scrubPosition: Double = 0

    private enum Import {
        case audio, lyrics

        var types: [UTType] {
            switch self {
            case .audio: [.audio]
            case .lyrics: [UTType(filenameExtension: "lrc") ?? .plainText, .plainText]
            }
        }
    }

    var body: some View {
        Form {
            Section {
                Text(practice.title)
                    .font(.headline)
                    .accessibilityIdentifier("karaokeTrackTitle")
                lyricDisplay
                Slider(value: playhead, in: 0...max(0.1, practice.duration), onEditingChanged: updateScrubbing)
                    .disabled(practice.duration == 0)
                    .accessibilityLabel("播放进度")
                HStack {
                    Text(timeLabel(scrubbing ? scrubPosition : practice.position))
                    Spacer()
                    Text(timeLabel(practice.duration))
                }
                .font(.footnote.monospacedDigit())
                .foregroundStyle(.secondary)
                Button(action: practice.togglePlayback) {
                    Label(practice.playing ? "暂停伴奏" : "播放伴奏",
                          systemImage: practice.playing ? "pause.fill" : "play.fill")
                }
                .disabled(practice.duration == 0)
                .accessibilityIdentifier("karaokePlay")
            }

            Section("人声返听") {
                Button {
                    Task { await practice.toggleMonitoring() }
                } label: {
                    Label(practice.monitoring ? "关闭返听" : practice.requestingMicrophone
                          ? "正在开启返听…" : "开启 iPhone 麦克风返听",
                          systemImage: practice.monitoring ? "mic.slash" : "mic")
                }
                .disabled(practice.requestingMicrophone || practice.duration == 0)
                .accessibilityIdentifier("karaokeMonitor")
                if !practice.message.isEmpty {
                    Text(practice.message).font(.footnote).foregroundStyle(.secondary)
                }
                if practice.monitoring {
                    Text(practice.monitorProtection).font(.footnote).foregroundStyle(.secondary)
                    ProgressView("麦克风电平", value: practice.microphoneLevel)
                }
                if practice.playing && practice.monitoring {
                    Button(practice.calibratingBacking ? "正在校准…" : "校准伴奏串音",
                           action: practice.calibrateBacking)
                        .disabled(practice.calibratingBacking)
                }
                gainSlider("人声", value: $practice.voiceGain, range: -24...18, step: 1,
                           label: "\(Int(practice.voiceGain)) dB")
                gainSlider("伴奏", value: $practice.musicVolume, range: 0...1, step: 0.05,
                           label: "\(Int((practice.musicVolume * 100).rounded()))%")
                Toggle("人声混响", isOn: $practice.reverbOn)
            }

            Section {
                LabeledContent("输出", value: practice.outputName.isEmpty ? "未识别" : practice.outputName)
                    .accessibilityIdentifier("karaokeOutput")
                LabeledContent("麦克风", value: practice.inputName)
                if !practice.routeTiming.isEmpty {
                    Text(practice.routeTiming)
                        .font(.footnote.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
            } header: {
                Text("音频路由")
            } footer: {
                Text("在 iPhone 控制中心切换扬声器或 Rokid。系统报告的时延用于比较路由，完整返听延迟以实际听感或外录测量为准。")
            }

            Section("本地素材") {
                Button("导入伴奏文件") { select(.audio) }
                Button("导入 LRC 歌词") { select(.lyrics) }
                Button("恢复内置练唱") { runImport { try practice.useDemo() } }
                Stepper(value: $practice.lyricsOffset, in: -2...2, step: 0.1) {
                    LabeledContent("歌词偏移", value: offsetLabel)
                }
                .disabled(practice.lyrics.lines.isEmpty)
            }
        }
        .navigationTitle("本地练唱")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            practice.prepare()
            while !Task.isCancelled {
                if !scrubbing { practice.refreshPosition() }
                try? await Task.sleep(for: .milliseconds(50))
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification).receive(on: RunLoop.main)) {
            practice.routeChanged($0)
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification).receive(on: RunLoop.main)) { notification in
            if notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
                == AVAudioSession.InterruptionType.began.rawValue {
                practice.stop()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .AVAudioEngineConfigurationChange).receive(on: RunLoop.main)) {
            practice.recoverIfEngineStopped($0)
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { practice.stop() }
        }
        .onDisappear { practice.close() }
        .fileImporter(isPresented: $showImporter,
                      allowedContentTypes: importing?.types ?? [.audio]) { result in
            guard let importing else { return }
            runImport {
                let url = try result.get()
                switch importing {
                case .audio: try practice.importAudio(url)
                case .lyrics: try practice.importLyrics(url)
                }
            }
            self.importing = nil
        }
    }

    private var lyricDisplay: some View {
        let frame = practice.lyrics.frame(at: practice.position - practice.lyricsOffset)
        return VStack(alignment: .leading, spacing: 6) {
            Text(frame.current ?? (practice.lyrics.lines.isEmpty ? "暂无歌词" : "等待第一句"))
                .font(.title2.weight(.semibold))
                .accessibilityIdentifier("karaokeCurrentLyric")
            if let next = frame.next {
                Text(next).foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 4)
    }

    private var playhead: Binding<Double> {
        Binding(get: { scrubbing ? scrubPosition : practice.position },
                set: { scrubPosition = $0 })
    }

    private func updateScrubbing(_ editing: Bool) {
        if editing {
            scrubPosition = practice.position
            scrubbing = true
        } else {
            scrubbing = false
            practice.seek(to: scrubPosition)
        }
    }

    private func gainSlider(_ name: String, value: Binding<Double>, range: ClosedRange<Double>,
                            step: Double, label: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            LabeledContent(name, value: label)
            Slider(value: value, in: range, step: step)
                .accessibilityLabel(name + "音量")
        }
    }

    private var offsetLabel: String {
        let milliseconds = Int((practice.lyricsOffset * 1_000).rounded())
        if milliseconds == 0 { return "0 ms" }
        return milliseconds > 0 ? "推迟 \(milliseconds) ms" : "提前 \(-milliseconds) ms"
    }

    private func timeLabel(_ value: TimeInterval) -> String {
        let seconds = Int(max(0, value))
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }

    private func select(_ file: Import) {
        importing = file
        showImporter = true
    }

    private func runImport(_ action: () throws -> Void) {
        do { try action() }
        catch { practice.showImportError(error) }
    }
}
