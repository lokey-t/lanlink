import AppKit
import AVFoundation
import CoreMedia
import CoreAudio
import AudioToolbox
import ScreenCaptureKit

enum StreamAudio {
    static let sampleRate = 48_000.0
    static let samplesPerPacket: AVAudioFrameCount = 960
    static let packetBytes = Int(samplesPerPacket) * 4

    private static func readProperty(_ device: AudioObjectID, _ address: AudioObjectPropertyAddress) throws -> UInt32 {
        var address = address, value: UInt32 = 0, size: UInt32 = 4
        guard AudioObjectGetPropertyData(device, &address, 0, nil, &size, &value) == noErr, size == 4
        else { throw CocoaError(.fileReadUnknown) }
        return value
    }

    private static func defaultOutput() throws -> AudioDeviceID {
        try readProperty(AudioObjectID(kAudioObjectSystemObject),
                         AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultOutputDevice,
                                                    mScope: kAudioObjectPropertyScopeGlobal,
                                                    mElement: kAudioObjectPropertyElementMain))
    }

    // ScreenCaptureKit captures the mix before the device's output controls.
    // Keep the restore path independent of capture, which may be force-stopped.
    static func muteWhileConnected() throws {
        let input = FileHandle.standardInput, output = FileHandle.standardOutput
        try output.write(contentsOf: Data([1]))
        guard try input.read(upToCount: 1)?.first == 1 else { return }
        let device = try defaultOutput()
        // A volume scalar is Float32. Preserve its exact bits on devices without mute.
        for selector in [kAudioDevicePropertyMute, kAudioHardwareServiceDeviceProperty_VirtualMainVolume] {
            var address = AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioDevicePropertyScopeOutput,
                                                      mElement: kAudioObjectPropertyElementMain)
            var writable = DarwinBoolean(false)
            guard AudioObjectIsPropertySettable(device, &address, &writable) == noErr, writable.boolValue,
                  var original = try? readProperty(device, address) else { continue }
            var silent: UInt32 = selector == kAudioDevicePropertyMute ? 1 : 0
            let changed = original != silent
            if changed && AudioObjectSetPropertyData(device, &address, 0, nil, 4, &silent) != noErr { continue }
            defer {
                // Respect a manual volume change during forwarding.
                if changed && (try? readProperty(device, address)) == silent {
                    AudioObjectSetPropertyData(device, &address, 0, nil, 4, &original)
                }
            }
            try output.write(contentsOf: Data([2]))
            while let pulse = try input.read(upToCount: 1), !pulse.isEmpty {
                if try defaultOutput() != device {
                    try output.write(contentsOf: Data([3]))
                    break
                }
            }
            return
        }
        throw CocoaError(.fileWriteUnknown)
    }

    static func capture() -> Never {
        guard CGPreflightScreenCaptureAccess() else { exit(77) }
        Task { @MainActor in
            do {
                let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
                guard let display = content.displays.first(where: { $0.displayID == CGMainDisplayID() }) else { exit(1) }
                let filter = SCContentFilter(display: display, excludingWindows: [])
                let config = SCStreamConfiguration()
                config.capturesAudio = true
                config.excludesCurrentProcessAudio = true
                config.sampleRate = Int(sampleRate)
                config.channelCount = 2
                let source = AudioCapture()
                let stream = SCStream(filter: filter, configuration: config, delegate: source)
                try stream.addStreamOutput(source, type: .audio, sampleHandlerQueue: DispatchQueue(label: "lanlink.audio.capture"))
                try await stream.startCapture()
                source.stream = stream
                activeCapture = source
            } catch {
                exit(1)
            }
        }
        dispatchMain()
    }

    private static var activeCapture: AudioCapture?
    private final class AudioCapture: NSObject, SCStreamOutput, SCStreamDelegate {
        var stream: SCStream?

        func stream(_ stream: SCStream, didStopWithError error: Error) { exit(1) }

        func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
            guard type == .audio, sample.isValid, sample.numSamples > 0,
                  let description = CMSampleBufferGetFormatDescription(sample),
                  let streamDescription = CMAudioFormatDescriptionGetStreamBasicDescription(description),
                  let format = AVAudioFormat(streamDescription: streamDescription),
                  format.commonFormat == .pcmFormatFloat32, format.channelCount == 2,
                  format.sampleRate == StreamAudio.sampleRate,
                  let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(sample.numSamples))
            else { return }
            buffer.frameLength = AVAudioFrameCount(sample.numSamples)
            guard CMSampleBufferCopyPCMDataIntoAudioBufferList(sample, at: 0, frameCount: Int32(sample.numSamples),
                                                              into: buffer.mutableAudioBufferList) == 0,
                  let channels = buffer.floatChannelData else { return }
            let stride = format.isInterleaved ? 2 : 1
            let left = channels[0], right = format.isInterleaved ? channels[0].advanced(by: 1) : channels[1]
            var pcm = [Int16]()
            pcm.reserveCapacity(sample.numSamples * 2)
            for index in 0..<sample.numSamples {
                pcm.append(pcm16(left[index * stride]))
                pcm.append(pcm16(right[index * stride]))
            }
            FileHandle.standardOutput.write(pcm.withUnsafeBufferPointer { Data(buffer: $0) })
        }

        private func pcm16(_ value: Float) -> Int16 {
            guard value.isFinite else { return 0 }
            return Int16(min(1, max(-1, value)) * 32767).littleEndian
        }
    }

    static func virtualDevice() -> AudioDeviceID? {
        var prop = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDevices,
                                              mScope: kAudioObjectPropertyScopeGlobal,
                                              mElement: kAudioObjectPropertyElementMain)
        let system = AudioObjectID(kAudioObjectSystemObject)
        var size: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(system, &prop, 0, nil, &size) == noErr else { return nil }
        guard size > 0, Int(size) % MemoryLayout<AudioDeviceID>.stride == 0 else { return nil }
        var ids = [AudioDeviceID](repeating: 0, count: Int(size) / MemoryLayout<AudioDeviceID>.stride)
        guard AudioObjectGetPropertyData(system, &prop, 0, nil, &size, &ids) == noErr else { return nil }
        // Match the HAL device UID, never a user-editable display name.
        prop.mSelector = kAudioDevicePropertyDeviceUID
        for id in ids {
            var uid: Unmanaged<CFString>?
            var bytes = UInt32(MemoryLayout.size(ofValue: uid))
            guard AudioObjectGetPropertyData(id, &prop, 0, nil, &bytes, &uid) == noErr,
                  let value = uid?.takeRetainedValue(), (value as String) == "com.lanlink.virtualmic.device" else { continue }
            for scope in [kAudioObjectPropertyScopeInput, kAudioObjectPropertyScopeOutput] {
                var streams = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyStreams, mScope: scope,
                                                         mElement: kAudioObjectPropertyElementMain)
                guard AudioObjectGetPropertyDataSize(id, &streams, 0, nil, &bytes) == noErr, bytes >= 4 else { return nil }
            }
            return id
        }
        return nil
    }

    static func microphone() -> Never {
        // Reconnecting a stream must not display a permission dialog.
        guard AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else { exit(77) }
        DispatchQueue.global().async {
            let engine = AVAudioEngine()
            let node = engine.inputNode
            // Do not relay a remote microphone to a second peer if it was
            // selected as the system input outside LanLink.
            if let device = virtualDevice() {
                var actual = AudioDeviceID(0)
                var size = UInt32(MemoryLayout.size(ofValue: actual))
                guard let unit = node.audioUnit,
                      AudioUnitGetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global,
                                           0, &actual, &size) == noErr, actual != device else { exit(1) }
            }
            let source = node.outputFormat(forBus: 0)
            guard source.sampleRate > 0, source.channelCount > 0,
                  let target = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: sampleRate, channels: 2, interleaved: true),
                  let converter = AVAudioConverter(from: source, to: target) else { exit(1) }
            node.installTap(onBus: 0, bufferSize: 960, format: source) { input, _ in
                var sent = false
                var error: NSError?
                let capacity = AVAudioFrameCount(ceil(Double(input.frameLength) * sampleRate / source.sampleRate)) + 64
                guard let output = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: capacity) else { return }
                let result = converter.convert(to: output, error: &error) { _, status in
                    if sent { status.pointee = .noDataNow; return nil }
                    sent = true
                    status.pointee = .haveData
                    return input
                }
                guard result != .error else { exit(1) }
                if let data = output.audioBufferList.pointee.mBuffers.mData, output.frameLength > 0 {
                    FileHandle.standardOutput.write(Data(bytes: data, count: Int(output.frameLength) * 4))
                }
            }
            do { try engine.start() } catch { exit(1) }
            withExtendedLifetime(engine) { while true { Thread.sleep(forTimeInterval: 10) } }
        }
        dispatchMain()
    }

    static func play(virtual: Bool = false) throws {
        let input = FileHandle.standardInput
        let engine = AVAudioEngine()
        if virtual {
            guard var device = virtualDevice(), let unit = engine.outputNode.audioUnit,
                  AudioUnitSetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global,
                                       0, &device, UInt32(MemoryLayout<AudioDeviceID>.size)) == noErr
            else { throw CocoaError(.fileNoSuchFile) }
        }
        let player = AVAudioPlayerNode()
        let format = AVAudioFormat(standardFormatWithSampleRate: sampleRate, channels: 2)!
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
        try engine.start()
        defer { player.stop(); engine.stop() }
        FileHandle.standardOutput.write(Data([1]))
        let slots = DispatchSemaphore(value: virtual ? 2 : 5)
        while true {
            var data = Data()
            while data.count < packetBytes {
                guard let part = try input.read(upToCount: packetBytes - data.count), !part.isEmpty else { return }
                data.append(part)
            }
            slots.wait()
            let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: samplesPerPacket)!
            buffer.frameLength = samplesPerPacket
            let channels = buffer.floatChannelData!
            data.withUnsafeBytes { bytes in
                for index in 0..<Int(samplesPerPacket) {
                    channels[0][index] = Float(Int16(littleEndian: bytes.loadUnaligned(fromByteOffset: index * 4, as: Int16.self))) / 32768
                    channels[1][index] = Float(Int16(littleEndian: bytes.loadUnaligned(fromByteOffset: index * 4 + 2, as: Int16.self))) / 32768
                }
            }
            player.scheduleBuffer(buffer, completionCallbackType: .dataRendered) { _ in slots.signal() }
            if !player.isPlaying { player.play() }
        }
    }
}
