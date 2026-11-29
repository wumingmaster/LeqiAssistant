import Foundation

nonisolated struct PracticeFeedbackGuard {
    private var sustainedTime: TimeInterval = 0

    mutating func observe(rms: Float, peak: Float, duration: TimeInterval) -> Bool {
        let sustainedTone = rms >= 0.06 && peak <= 2.4 * rms
        let highLevel = rms >= 0.25
        if sustainedTone || highLevel {
            sustainedTime += duration
        } else {
            sustainedTime = max(0, sustainedTime - 2 * duration)
        }
        return sustainedTime >= 0.65
    }
}
