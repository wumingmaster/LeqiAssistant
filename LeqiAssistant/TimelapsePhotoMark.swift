import Combine
import Foundation
import RGCxrClient

@MainActor
enum TimelapsePhotoMark {
    struct Snapshot {
        let lastID: Int64
        let count: Int
        let device: String?
    }

    enum Outcome {
        case snapshot(Snapshot)
        case failure(String)
    }

    enum DeleteOutcome {
        case deleted, missing, changed
        case failure(String)
    }

    private enum ExchangeError: Error {
        case disconnected, timedOut
    }

    static func read(after: Int64? = nil, expected: Int = 0) async -> Outcome {
        let window = after.map { ":\($0):\(expected)" } ?? ""
        do {
            return try await exchange(command: "PHOTO_TIMELAPSE_MARK", suffix: window, openAttempt: after == nil ? 1 : 3) { id, text in
                if let match = text.range(of: "TIMELAPSE_MARK_OK:\(id):") {
                    let payload = text[match.upperBound...]
                    let numeric = payload.prefix { $0 == ":" || ($0.isASCII && $0.isNumber) }
                    let fields = numeric.split(separator: ":", omittingEmptySubsequences: false)
                    guard fields.count == 2, let lastID = Int64(fields[0]), let count = Int(fields[1]),
                          lastID >= (after ?? 0), count >= 0 else { return nil }
                    // The delimiter also ends the numeric prefix on iPhone builds
                    // that only understand the original two-field reply.
                    let tail = payload.dropFirst(numeric.count)
                    let key = tail.first == "|" ? tail.dropFirst().prefix(32) : ""
                    let device = key.count == 32 && key.allSatisfy { "0123456789abcdef".contains($0) } ? String(key) : nil
                    return .snapshot(Snapshot(lastID: lastID, count: count, device: device))
                }
                if text.contains("TIMELAPSE_MARK_ERROR:\(id):permission") {
                    return .failure("请在眼镜上允许配套 App 访问照片，再重试。")
                }
                return text.contains("TIMELAPSE_MARK_ERROR:\(id):") ? .failure("眼镜无法读取相册。") : nil
            }
        } catch ExchangeError.disconnected {
            return .failure("眼镜已断开连接。")
        } catch {
            return .failure("眼镜配套未响应。请确认已安装 0.56 或更新版本。")
        }
    }

    static func delete(device: String, photoID: Int64, digest: String) async -> DeleteOutcome {
        do {
            return try await exchange(command: "PHOTO_TIMELAPSE_DELETE", suffix: ":\(device):\(photoID):\(digest)", openAttempt: 1) { id, text in
                guard let match = text.range(of: "TIMELAPSE_DELETE_RESULT:\(id):") else { return nil }
                switch text[match.upperBound...].prefix(while: { $0.isASCII && $0.isLowercase }) {
                case "deleted": return .deleted
                case "missing": return .missing
                case "changed": return .changed
                case "device": return .failure("请连接拍摄这段视频时使用的眼镜。")
                case "permission": return .failure("眼镜尚未允许删除照片。请在眼镜上授权后重试。")
                case "error": return .failure("眼镜无法删除照片，剩余原片可稍后重试。")
                default: return nil
                }
            }
        } catch ExchangeError.disconnected {
            return .failure("眼镜已断开连接，剩余原片可稍后重试。")
        } catch {
            return .failure("眼镜配套未响应，请重新连接后再试。")
        }
    }

    private static func exchange<Value>(
        command: String, suffix: String, openAttempt: Int, parse: @escaping (String, String) -> Value?
    ) async throws -> Value {
        let client = CxrClient.shared
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let payload = Data("\(command):\(id)\(suffix)".utf8)
        client.setNotifyEventListenCmds(["rk_custom_key", RGCxrCmd.Schedule.rawValue])

        return try await withCheckedThrowingContinuation { continuation in
            var subscriptions = Set<AnyCancellable>()
            var retry: Task<Void, Never>?
            var finished = false

            func finish(_ outcome: Result<Value, Error>) {
                guard !finished else { return }
                finished = true
                retry?.cancel()
                subscriptions.removeAll()
                continuation.resume(with: outcome)
            }

            func receive(_ text: String) {
                if let value = parse(id, text) { finish(.success(value)) }
            }

            client.notifyEventPublisher.receive(on: DispatchQueue.main).sink { event in
                for payload in [event.payload, event.payloadEx].compactMap({ $0 }) {
                    if let text = String(data: payload, encoding: .utf8) { receive(text) }
                }
            }.store(in: &subscriptions)
            RGCxrClientBLE.shared.notifyPublisher.receive(on: DispatchQueue.main)
                .sink { receive($0) }.store(in: &subscriptions)

            retry = Task {
                do {
                    for attempt in 0..<6 {
                        guard GlassesSDK.isConnected else {
                            finish(.failure(ExchangeError.disconnected))
                            return
                        }
                        if attempt == openAttempt {
                            client.openApp(activityName: GlassesSDK.glassesActivity, url: "") { _ in }
                        }
                        client.sendCustomCmd(cmd: "rk_custom_client", payload: payload)
                        try await Task.sleep(for: .seconds(2))
                    }
                    finish(.failure(ExchangeError.timedOut))
                } catch {
                    // A response arrived and cancelled the retry timer.
                }
            }
        }
    }
}
