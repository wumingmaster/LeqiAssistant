import Foundation

nonisolated struct PracticeBackingGate {
    private var elapsed: TimeInterval = 0
    private var samples: [Float] = []
    private var backingLevel: Float?
    private var hold: TimeInterval = 0
    private var phraseLevel: Float = 0
    private var timeSinceVoice: TimeInterval = 0
    private(set) var calibrating = false
    private(set) var open = true
    var hasCalibration: Bool { backingLevel != nil }

    mutating func begin() {
        elapsed = 0
        samples.removeAll(keepingCapacity: true)
        hold = 0
        phraseLevel = 0
        timeSinceVoice = 0
        calibrating = true
        open = false
    }

    mutating func reset() {
        self = Self()
    }

    mutating func observe(rms: Float, duration: TimeInterval, echoProtection: Bool = false) -> Bool {
        if calibrating {
            samples.append(rms)
            elapsed += duration
            guard elapsed >= 2 else { return false }
            let readings = samples.sorted()
            backingLevel = max(0.003, readings[Int(Double(readings.count - 1) * 0.9)])
            samples.removeAll(keepingCapacity: true)
            calibrating = false
            return true
        }
        guard let backingLevel else { return false }
        var threshold = backingLevel * (open ? 1.55 : 2.2)
        if echoProtection && !open {
            // Bluetooth playback can return after the gate has closed.
            let echoWeight = Float(min(1, max(0, (0.45 - timeSinceVoice) / 0.25)))
            threshold = max(threshold, phraseLevel * 0.5 * echoWeight)
        }
        if rms >= threshold {
            phraseLevel = open ? max(rms, phraseLevel * 0.9) : rms
            timeSinceVoice = 0
            hold = 0.06
            open = true
        } else {
            timeSinceVoice += duration
            hold = max(0, hold - duration)
            if hold == 0 { open = false }
        }
        return false
    }
}
