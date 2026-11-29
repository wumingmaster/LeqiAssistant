import AudioToolbox
import AVFoundation

enum PracticeVoiceExpander {
    static func make() throws -> AVAudioUnitEffect {
        let description = AudioComponentDescription(
            componentType: kAudioUnitType_Effect,
            componentSubType: kAudioUnitSubType_DynamicsProcessor,
            componentManufacturer: kAudioUnitManufacturer_Apple,
            componentFlags: 0,
            componentFlagsMask: 0
        )
        let effect = AVAudioUnitEffect(audioComponentDescription: description)
        let parameters: [(AudioUnitParameterID, AudioUnitParameterValue)] = [
            (kDynamicsProcessorParam_ExpansionThreshold, -42),
            (kDynamicsProcessorParam_ExpansionRatio, 8),
            (kDynamicsProcessorParam_AttackTime, 0.002),
            (kDynamicsProcessorParam_ReleaseTime, 0.04),
            (kDynamicsProcessorParam_Threshold, -5),
            (kDynamicsProcessorParam_HeadRoom, 5),
        ]
        for (parameter, value) in parameters {
            let status = AudioUnitSetParameter(effect.audioUnit, parameter, kAudioUnitScope_Global, 0, value, 0)
            guard status == noErr else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        }
        return effect
    }
}
