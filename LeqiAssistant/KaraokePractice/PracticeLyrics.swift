import Foundation

struct PracticeLyrics {
    struct Line: Equatable {
        let time: TimeInterval
        let text: String
    }

    let lines: [Line]

    init(_ source: String = "") {
        let tag = #/\[([0-9]+):([0-9]{2})(?:[.:]([0-9]{1,3}))?\]/#
        let offsetTag = #/\[offset:([+-]?[0-9]+)\]/#
        let offset = source.firstMatch(of: offsetTag).flatMap { Double($0.1) }.map { $0 / 1_000 } ?? 0
        var parsed: [Line] = []
        for row in source.split(whereSeparator: \.isNewline) {
            let tags = row.matches(of: tag)
            guard let last = tags.last else { continue }
            let text = row[last.range.upperBound...].trimmingCharacters(in: .whitespaces)
            guard !text.isEmpty else { continue }
            for item in tags {
                guard let minutes = Double(item.1), let seconds = Double(item.2), seconds < 60 else { continue }
                let fraction = item.3.flatMap { Double("0." + $0) } ?? 0
                let time = minutes * 60 + seconds + fraction + offset
                guard time.isFinite else { continue }
                parsed.append(Line(time: max(0, time), text: text))
            }
        }
        lines = parsed.sorted { $0.time < $1.time }
    }

    func frame(at time: TimeInterval) -> (current: String?, next: String?) {
        var low = 0
        var high = lines.count
        while low < high {
            let middle = (low + high) / 2
            if lines[middle].time <= time { low = middle + 1 }
            else { high = middle }
        }
        return (low > 0 ? lines[low - 1].text : nil, low < lines.count ? lines[low].text : nil)
    }
}
