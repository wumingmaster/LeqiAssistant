import AVFoundation
import Foundation

struct USBRecorder: Sendable {
    struct Failure: LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }

    struct Recording: Sendable {
        let id = UUID().uuidString.lowercased()
        var remoteVideo: String { "/data/local/tmp/leqi-hud-\(id).mp4" }
        var remotePID: String { "/data/local/tmp/leqi-hud-\(id).pid" }

        var activeCheck: String {
            """
            pid=$(cat '\(remotePID)' 2>/dev/null) || exit 1
            case "$pid" in ''|*[!0-9]*) exit 1 ;; esac
            tr '\\000' '\\n' < "/proc/$pid/cmdline" | grep -Fxq '\(remoteVideo)' || exit 1
            """
        }
    }

    static let timeLimit = 180
    let executable: URL

    func checkConnection() throws {
        let lines = try run(["devices", "-l"]).split(separator: "\n")
        let usb = lines.filter { $0.split(whereSeparator: \.isWhitespace).contains { $0.hasPrefix("usb:") } }
        guard usb.count == 1 else {
            throw Failure(message: usb.isEmpty ? "请用 USB 数据线连接眼镜。" : "请只保留一台 USB 调试设备。")
        }
        guard usb[0].split(whereSeparator: \.isWhitespace).dropFirst().first == "device" else {
            throw Failure(message: "请在眼镜上允许 USB 调试，然后重新检查连接。")
        }
    }

    func start(_ recording: Recording) throws {
        try checkConnection()
        _ = try run(["-d", "shell", "-T", """
            echo $$ > '\(recording.remotePID)' || exit 1
            exec screenrecord --time-limit \(Self.timeLimit) --bit-rate 3M '\(recording.remoteVideo)'
            """])
    }

    func isRunning(_ recording: Recording) -> Bool {
        (try? run(["-d", "shell", "-T", recording.activeCheck])) != nil
    }

    func stop(_ recording: Recording) throws {
        _ = try run(["-d", "shell", "-T", recording.activeCheck + "\nkill -INT \"$pid\""])
    }

    func save(_ recording: Recording, to destination: URL) async throws {
        let staged = destination.deletingLastPathComponent().appendingPathComponent(".leqi-\(recording.id).mp4")
        defer { try? FileManager.default.removeItem(at: staged) }
        _ = try run(["-d", "pull", recording.remoteVideo, staged.path])
        let asset = AVURLAsset(url: staged)
        let duration = try await asset.load(.duration).seconds
        let tracks = try await asset.loadTracks(withMediaType: .video)
        guard !tracks.isEmpty, duration.isFinite, duration > 0 else {
            throw Failure(message: "没有录到有效画面。请保持眼镜亮屏并再录几秒。")
        }
        try staged.withUnsafeFileSystemRepresentation { source in
            try destination.withUnsafeFileSystemRepresentation { target in
                guard let source, let target, rename(source, target) == 0 else {
                    throw Failure(message: "写入 MP4 失败，请检查保存目录是否可写。")
                }
            }
        }
        cleanUp(recording, includeVideo: true)
    }

    func cleanUp(_ recording: Recording, includeVideo: Bool) {
        _ = try? run(["-d", "shell", "unlink", recording.remotePID])
        if includeVideo { _ = try? run(["-d", "shell", "unlink", recording.remoteVideo]) }
    }

    private func run(_ arguments: [String]) throws -> String {
        let pipe = Pipe()
        let process = Process()
        process.executableURL = executable
        process.arguments = arguments
        process.standardOutput = pipe
        process.standardError = pipe
        try process.run()
        let output = String(decoding: pipe.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
        process.waitUntilExit()
        guard process.terminationStatus == 0 else {
            let detail = output.trimmingCharacters(in: .whitespacesAndNewlines)
            if detail.contains("INVALID_LAYER_STACK") || detail.contains("display state") {
                throw Failure(message: "眼镜屏幕未点亮。请戴上眼镜，打开要录的界面后再开始。")
            }
            throw Failure(message: detail.isEmpty ? "眼镜未响应录屏操作。" : detail)
        }
        return output
    }
}
