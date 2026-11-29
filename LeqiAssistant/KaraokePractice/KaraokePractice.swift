import AVFoundation
import Combine
import Foundation

@MainActor
final class KaraokePractice: ObservableObject {
    @Published private(set) var title = "晚风练唱"
    @Published private(set) var lyrics = PracticeLyrics()
    @Published private(set) var position: TimeInterval = 0
    @Published private(set) var duration: TimeInterval = 0
    @Published private(set) var playing = false
    @Published private(set) var monitoring = false
    @Published private(set) var requestingMicrophone = false
    @Published private(set) var inputName = "未开启"
    @Published private(set) var outputName = ""
    @Published private(set) var routeTiming = ""
    @Published private(set) var monitorProtection = ""
    @Published private(set) var microphoneLevel: Double = 0
    @Published private(set) var calibratingBacking = false
    @Published private(set) var message = ""
    @Published var lyricsOffset: Double = 0
    @Published var musicVolume: Double = 0.55 {
        didSet {
            musicMixer?.outputVolume = Float(musicVolume)
            if musicVolume != oldValue, calibratingBacking || backingGate.hasCalibration {
                resetBackingGate()
                message = "伴奏音量已调整，可重新校准串音。"
            }
        }
    }
    @Published var voiceGain: Double = -15 {
        didSet { applyVoiceGain() }
    }
    @Published var reverbOn = false {
        didSet { reverb?.bypass = !reverbOn }
    }

    private let session = AVAudioSession.sharedInstance()
    private var file: AVAudioFile?
    private var importedFile: URL?
    private var engine: AVAudioEngine?
    private var player: AVAudioPlayerNode?
    private var musicMixer: AVAudioMixerNode?
    private var voiceEQ: AVAudioUnitEQ?
    private var reverb: AVAudioUnitReverb?
    private var segmentStart: TimeInterval = 0
    private var audioActive = false
    private var permissionRequest = 0
    private var scheduledSegment = 0
    private var monitoredInput: AVAudioInputNode?
    private var monitorRoute: [String] = []
    private var bluetoothMonitor = false
    private var meterGeneration = 0
    private var feedbackGuard = PracticeFeedbackGuard()
    private var backingGate = PracticeBackingGate()

    func prepare() {
        guard file == nil else { return }
        do { try useDemo() }
        catch { message = error.localizedDescription }
        updateRoute()
    }

    func useDemo() throws {
        guard let audio = Bundle.main.url(forResource: "LeqiPractice", withExtension: "m4a"),
              let lrc = Bundle.main.url(forResource: "LeqiPractice", withExtension: "lrc") else {
            throw PracticeError.missingDemo
        }
        let parsed = PracticeLyrics(try String(contentsOf: lrc, encoding: .utf8))
        try selectAudio(audio, title: "晚风练唱", cached: false)
        lyrics = parsed
    }

    func importAudio(_ url: URL) throws {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        let copy = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString).appendingPathExtension(url.pathExtension)
        try FileManager.default.copyItem(at: url, to: copy)
        do {
            try selectAudio(copy, title: url.deletingPathExtension().lastPathComponent, cached: true)
            lyrics = PracticeLyrics()
        } catch {
            try? FileManager.default.removeItem(at: copy)
            throw error
        }
    }

    func importLyrics(_ url: URL) throws {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        let data = try Data(contentsOf: url)
        let source = String(data: data, encoding: .utf8)
            ?? String(data: data, encoding: .utf16)
        guard let source else { throw PracticeError.lyricFormat }
        let parsed = PracticeLyrics(source)
        guard !parsed.lines.isEmpty else { throw PracticeError.lyricFormat }
        lyrics = parsed
        lyricsOffset = 0
        message = ""
    }

    private func selectAudio(_ url: URL, title: String, cached: Bool) throws {
        let audio = try AVAudioFile(forReading: url)
        guard audio.length > 0, audio.processingFormat.sampleRate > 0 else { throw PracticeError.emptyAudio }
        stop()
        file = audio
        if let importedFile { try? FileManager.default.removeItem(at: importedFile) }
        importedFile = cached ? url : nil
        self.title = title
        duration = Double(audio.length) / audio.processingFormat.sampleRate
        position = 0
        lyricsOffset = 0
        message = ""
    }

    func togglePlayback() {
        if playing {
            refreshPosition()
            cancelSegment()
            if !monitoring { stopAudio() }
        } else {
            startPlayback()
        }
    }

    func seek(to time: TimeInterval) {
        let resume = playing
        cancelSegment()
        position = min(duration, max(0, time))
        if resume, position < duration { startPlayback() }
        else if !monitoring { stopAudio() }
    }

    private func startPlayback() {
        guard file != nil else { return }
        if position >= duration { position = 0 }
        do {
            if engine?.isRunning != true { try startEngine(microphone: monitoring) }
            try scheduleAndPlay()
            message = ""
        } catch {
            handle(error)
        }
    }

    func toggleMonitoring() async {
        guard !requestingMicrophone else { return }
        if monitoring {
            replaceRoute(microphone: false)
            return
        }
        permissionRequest += 1
        let request = permissionRequest
        requestingMicrophone = true
        message = "正在开启返听…"
        let allowed = await AVAudioApplication.requestRecordPermission()
        guard request == permissionRequest else { return }
        requestingMicrophone = false
        guard allowed else {
            message = "请在系统设置中允许乐奇助手访问麦克风。"
            return
        }
        replaceRoute(microphone: true)
    }

    private func replaceRoute(microphone: Bool) {
        let resume = playing
        refreshPosition()
        stopAudio()
        if !microphone, !resume { return }
        do {
            try startEngine(microphone: microphone)
            if resume { try scheduleAndPlay() }
            message = ""
        } catch {
            handle(error)
            if resume, microphone {
                let microphoneMessage = message
                startPlayback()
                if playing { message = microphoneMessage }
            }
        }
    }

    private func startEngine(microphone: Bool) throws {
        guard let file else { throw PracticeError.emptyAudio }
        try session.setCategory(microphone ? .playAndRecord : .playback,
                                mode: .default,
                                options: microphone ? [.defaultToSpeaker, .allowBluetoothA2DP] : [])
        try session.setPreferredIOBufferDuration(0.005)
        try session.setActive(true)
        audioActive = true
        if microphone, !session.currentRoute.inputs.contains(where: { $0.portType == .builtInMic }) {
            guard let phone = session.availableInputs?.first(where: { $0.portType == .builtInMic }) else {
                throw PracticeError.noBuiltInInput
            }
            try session.setPreferredInput(phone)
        }

        let graph = AVAudioEngine()
        let mic = microphone ? graph.inputNode : nil
        let builtInSpeaker = session.currentRoute.outputs.contains { $0.portType == .builtInSpeaker }
        bluetoothMonitor = microphone && session.currentRoute.outputs.contains { $0.portType == .bluetoothA2DP }
        if let mic, builtInSpeaker {
            do {
                try mic.setVoiceProcessingEnabled(true)
                mic.isVoiceProcessingAGCEnabled = false
            } catch {
                // Keep the selected route and use the feedback cutoff when voice processing is unavailable.
            }
        }
        let track = AVAudioPlayerNode()
        let music = AVAudioMixerNode()
        graph.attach(track)
        graph.attach(music)
        graph.connect(track, to: music, format: file.processingFormat)
        graph.connect(music, to: graph.mainMixerNode, format: nil)
        music.outputVolume = Float(musicVolume)
        graph.mainMixerNode.outputVolume = 0.5

        if let mic {
            let format = mic.outputFormat(forBus: 0)
            guard format.sampleRate > 0, format.channelCount > 0 else { throw PracticeError.noBuiltInInput }

            let ambience = AVAudioUnitReverb()
            ambience.loadFactoryPreset(.smallRoom)
            ambience.wetDryMix = bluetoothMonitor ? 8 : 18
            ambience.bypass = !reverbOn
            let voice = AVAudioUnitEQ(numberOfBands: 1)
            let filter = voice.bands[0]
            filter.filterType = .highPass
            filter.frequency = 95
            filter.bypass = false
            voice.globalGain = Float(voiceGain)

            let expander = try PracticeVoiceExpander.make()
            graph.attach(expander)
            graph.attach(voice)
            graph.attach(ambience)
            graph.connect(mic, to: expander, format: format)
            graph.connect(expander, to: voice, format: nil)
            graph.connect(voice, to: ambience, format: nil)
            graph.connect(ambience, to: graph.mainMixerNode, format: nil)
            voiceEQ = voice
            reverb = ambience
        }

        graph.prepare()
        try graph.start()
        if let mic {
            startMeter(on: mic)
            monitorRoute = outputRouteIDs()
            monitorProtection = mic.isVoiceProcessingEnabled ? "系统回声消除已开 · 防回授保护已开" : "低电平抑制与防回授保护已开"
        }
        engine = graph
        player = track
        musicMixer = music
        monitoring = microphone
        updateRoute()
    }

    private func outputRouteIDs() -> [String] {
        session.currentRoute.outputs.map(\.uid)
    }

    private func startMeter(on mic: AVAudioInputNode) {
        feedbackGuard = PracticeFeedbackGuard()
        meterGeneration += 1
        let generation = meterGeneration
        mic.installTap(onBus: 0, bufferSize: 1024, format: nil) { @Sendable [weak self] buffer, _ in
            guard let signal = Self.measure(buffer) else { return }
            Task { @MainActor [weak self] in
                self?.observeMicrophone(rms: signal.rms, peak: signal.peak,
                                        duration: signal.duration, generation: generation)
            }
        }
        monitoredInput = mic
    }

    nonisolated private static func measure(_ buffer: AVAudioPCMBuffer)
        -> (rms: Float, peak: Float, duration: TimeInterval)? {
        guard let samples = buffer.floatChannelData?.pointee, buffer.format.sampleRate > 0 else { return nil }
        let frames = Int(buffer.frameLength)
        guard frames > 0 else { return nil }
        var peak: Float = 0
        var energy: Float = 0
        for index in 0..<frames {
            let sample = samples[index]
            peak = max(peak, abs(sample))
            energy += sample * sample
        }
        return ((energy / Float(frames)).squareRoot(), peak, Double(frames) / buffer.format.sampleRate)
    }

    func calibrateBacking() {
        guard playing, monitoring else { return }
        backingGate.begin()
        calibratingBacking = true
        message = "请安静两秒，正在测伴奏串音…"
        applyVoiceGain()
    }

    private func resetBackingGate() {
        backingGate.reset()
        calibratingBacking = false
        applyVoiceGain()
    }

    private func applyVoiceGain() {
        let suppress = playing && !backingGate.open
        let target: Float = suppress ? -96 : Float(voiceGain)
        if voiceEQ?.globalGain != target { voiceEQ?.globalGain = target }
    }

    private func observeMicrophone(rms: Float, peak: Float, duration: TimeInterval, generation: Int) {
        guard monitoring, generation == meterGeneration else { return }
        microphoneLevel = min(1, Double(rms) * 5)
        if playing {
            if backingGate.observe(rms: rms, duration: duration, echoProtection: bluetoothMonitor) {
                calibratingBacking = false
                message = "已校准伴奏串音。靠近 iPhone 试唱。"
            }
            applyVoiceGain()
        }
        guard !calibratingBacking else { return }
        if feedbackGuard.observe(rms: rms, peak: peak, duration: duration) {
            voiceEQ?.globalGain = -96
            replaceRoute(microphone: false)
            message = "检测到持续高电平，已关闭返听。可降低人声或系统音量后重试。"
        }
    }

    private func scheduleAndPlay() throws {
        guard let player, let file else { throw PracticeError.emptyAudio }
        let format = file.processingFormat
        let start = AVAudioFramePosition(position * format.sampleRate)
        let remaining = file.length - start
        guard remaining > 0, remaining <= Int64(UInt32.max) else { throw PracticeError.emptyAudio }
        cancelSegment()
        segmentStart = position
        let segment = scheduledSegment
        player.scheduleSegment(file, startingFrame: start, frameCount: AVAudioFrameCount(remaining),
                               at: nil, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            Task { @MainActor [weak self] in self?.finish(segment: segment) }
        }
        player.play()
        playing = true
        applyVoiceGain()
    }

    private func finish(segment: Int) {
        guard segment == scheduledSegment, playing else { return }
        cancelSegment()
        position = duration
        if !monitoring { stopAudio() }
    }

    private func cancelSegment() {
        scheduledSegment += 1
        player?.stop()
        playing = false
        if calibratingBacking {
            resetBackingGate()
            message = "伴奏已暂停，串音校准结束。"
        }
        applyVoiceGain()
    }

    func refreshPosition() {
        guard playing, let engine, let player, let render = player.lastRenderTime,
              let clock = player.playerTime(forNodeTime: render), clock.sampleRate > 0 else { return }
        let seconds = Double(clock.sampleTime) / clock.sampleRate
        let audible = max(0, seconds - engine.outputNode.presentationLatency)
        position = min(duration, segmentStart + audible)
    }

    func routeChanged(_ notification: Notification) {
        let raw = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
        let reason = raw.flatMap(AVAudioSession.RouteChangeReason.init(rawValue:))
        if monitoring, outputRouteIDs() != monitorRoute,
           reason != .categoryChange, reason != .routeConfigurationChange {
            replaceRoute(microphone: false)
            message = "输出设备已切换，返听已关闭。可在新设备上重新开启。"
        } else {
            updateRoute()
        }
    }

    func recoverIfEngineStopped(_ notification: Notification) {
        guard let engine, notification.object as? AVAudioEngine === engine, !engine.isRunning else { return }
        let resume = playing
        let wasMonitoring = monitoring
        stop()
        if resume { startPlayback() }
        if wasMonitoring { message = "音频路由已变化，返听已关闭。可重新开启试听。" }
    }

    func stop() {
        permissionRequest += 1
        requestingMicrophone = false
        refreshPosition()
        stopAudio()
    }

    func close() {
        stop()
        if let importedFile { try? FileManager.default.removeItem(at: importedFile) }
        importedFile = nil
        file = nil
    }

    private func stopAudio() {
        meterGeneration += 1
        cancelSegment()
        engine?.stop()
        monitoredInput?.removeTap(onBus: 0)
        monitoredInput = nil
        monitorRoute = []
        bluetoothMonitor = false
        monitorProtection = ""
        microphoneLevel = 0
        engine = nil
        player = nil
        musicMixer = nil
        voiceEQ = nil
        reverb = nil
        monitoring = false
        resetBackingGate()
        if audioActive {
            try? session.setActive(false, options: .notifyOthersOnDeactivation)
            audioActive = false
        }
        updateRoute()
    }

    private func updateRoute() {
        let route = session.currentRoute
        inputName = monitoring ? (route.inputs.first?.portName ?? "无可用输入") : "未开启"
        outputName = route.outputs.map(\.portName).joined(separator: "、")
        routeTiming = monitoring ? "输入 \(ms(session.inputLatency)) · 输出 \(ms(session.outputLatency)) · 缓冲 \(ms(session.ioBufferDuration))" : ""
    }

    private func ms(_ seconds: TimeInterval) -> String { "\(Int((seconds * 1_000).rounded())) ms" }

    func handle(_ error: Error) {
        stop()
        message = error.localizedDescription
    }

    func showImportError(_ error: Error) { message = error.localizedDescription }

    private enum PracticeError: LocalizedError {
        case missingDemo, emptyAudio, lyricFormat, noBuiltInInput

        var errorDescription: String? {
            switch self {
            case .missingDemo: "内置练唱素材缺失。"
            case .emptyAudio: "无法播放这个音频文件。"
            case .lyricFormat: "请选择带时间标签的 UTF-8 或 UTF-16 LRC 歌词。"
            case .noBuiltInInput: "当前无法使用 iPhone 内置麦克风。"
            }
        }
    }
}
