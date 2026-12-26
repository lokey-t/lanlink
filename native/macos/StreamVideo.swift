import AppKit
import CoreMedia
import CoreVideo
import ScreenCaptureKit
import VideoToolbox

final class StreamVideo: NSObject, SCStreamOutput, SCStreamDelegate {
    private static var active: StreamVideo?
    private var stream: SCStream?
    private var encoder: VTCompressionSession?
    private let frameLock = NSLock()
    private let captureQueue = DispatchQueue(label: "lanlink.video.capture", qos: .userInteractive)
    private var v2 = ProcessInfo.processInfo.environment["LANLINK_MAC_PIPE"] == "2"
    private let separatePointer = ProcessInfo.processInfo.environment["LANLINK_MAC_POINTER"] == "1"
    private var hevc = false
    private var width: Int32 = 0, height: Int32 = 0
    private var ceiling: Int32 = 60, fps: Int32 = 60, requested: Int32 = 60
    private var updating = false
    private var longGOP = false
    private var skip = 0, skipped = 0
    private var lastPTS: Int64 = 0
    private var settle = 0
    private let intervals = [32, 55, 85, 120, 240, 550]
    private struct Stamp {
        let received: UInt64
        let captureUs: UInt32
        let cached: Bool
        let fps: UInt8
        let point: CGPoint?
    }
    private var stamps: [Int64: Stamp] = [:]
    private var outputPacket: (Data) -> Void = { FileHandle.standardOutput.write($0) }
    private var lastImage: CVPixelBuffer?
    private var staticRefresh: DispatchSourceTimer?
    private var commands = Data()
    private var forceKey = false

    #if LANLINK_MODEL_TEST
    // Exercise the production packetizer without requesting Screen Recording.
    static func synthetic(rate: Int32, hevc: Bool, count: Int = 48, paced: Bool = false,
                          consume: (Int, Data) throws -> Void) throws {
        let source = StreamVideo()
        source.v2 = true
        let lock = NSLock()
        var packets = [Data]()
        source.outputPacket = {
            lock.lock()
            packets.append($0)
            lock.unlock()
        }
        var received = 0
        func drain() throws {
            lock.lock()
            let batch = packets
            packets.removeAll()
            lock.unlock()
            for packet in batch {
                try autoreleasepool { try consume(received, packet) }
                received += 1
            }
        }
        source.configureEncoder(1920, 1080, rate, 12_000_000, hevc: hevc)
        guard let encoder = source.encoder else { fatalError("encoder") }
        defer { VTCompressionSessionInvalidate(encoder) }
        let start = DispatchTime.now().uptimeNanoseconds
        for i in 0..<count {
            if paced {
                let due = start + UInt64(i) * 1_000_000_000 / UInt64(rate)
                let now = DispatchTime.now().uptimeNanoseconds
                if due > now { Thread.sleep(forTimeInterval: Double(due - now) / 1e9) }
            }
            autoreleasepool { source.syntheticFrame(i, rate: rate, cached: i == count - 1) }
            try drain()
            precondition(i - received < 32, "encoder backlog")
        }
        precondition(VTCompressionSessionCompleteFrames(encoder, untilPresentationTimeStamp: .invalid) == noErr)
        try drain()
        precondition(received == count, "VT output count \(received)/\(count)")
    }

    private func syntheticFrame(_ i: Int, rate: Int32, cached: Bool) {
        var buffer: CVPixelBuffer?
        let attrs = [kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String:Any]]
        let code = CVPixelBufferCreate(nil, 1920, 1080, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                       attrs as CFDictionary, &buffer)
        guard code == kCVReturnSuccess, let buffer else { fatalError("NV12 allocation") }
        CVPixelBufferLockBaseAddress(buffer, [])
        for plane in 0..<2 {
            let bytes = CVPixelBufferGetBytesPerRowOfPlane(buffer, plane) * CVPixelBufferGetHeightOfPlane(buffer, plane)
            memset(CVPixelBufferGetBaseAddressOfPlane(buffer,plane)!, plane == 0 ? Int32(45 + (i % 16)*10) : 128, bytes)
        }
        CVPixelBufferUnlockBaseAddress(buffer, [])
        let step = i % (Int(rate) * 5)
        if step == 20 { applyCommands(Data([0,0x7a,0x12,0])) } // 8 Mbps
        if step == 32 { applyCommands(Data([0,0xb7,0x1b,0])) } // 12 Mbps
        if step == 8 {
            applyCommands(Data([0x81,0,0]))
            applyCommands(Data([3,0,0,0,0]))
            precondition(skip == 0)
        }
        encode(buffer, at: CMTime(value: Int64(i + 1), timescale: rate), cached: cached)
    }
    #endif

    static func run(_ arguments: ArraySlice<String>) -> Never {
        guard CGPreflightScreenCaptureAccess() else { exit(77) }
        let values = arguments.compactMap { Int32($0) }
        guard values.count == 4, (2...4096).contains(values[0]), (2...4096).contains(values[1]),
              [20,24,30,60,90,120].contains(values[2]), (500_000...30_000_000).contains(values[3])
        else { exit(1) }
        Task { @MainActor in
            let source = StreamVideo()
            active = source
            do { try await source.start(width: values[0], height: values[1], fps: values[2], bitrate: values[3]) }
            catch { exit(1) }
        }
        dispatchMain()
    }

    private func start(width: Int32, height: Int32, fps: Int32, bitrate: Int32) async throws {
        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        guard let display = content.displays.first(where: { $0.displayID == CGMainDisplayID() }) else { exit(1) }
        let mode = CGDisplayCopyDisplayMode(display.displayID)
        let refresh = mode?.refreshRate ?? 0
        // Variable-refresh displays can return zero from CGDisplayMode.
        let maximum = await MainActor.run {
            NSScreen.screens.first {
                ($0.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber)?.uint32Value == display.displayID
            }?.maximumFramesPerSecond ?? 60
        }
        ceiling = max(1, min(120, refresh > 0 ? Int32(refresh.rounded()) : Int32(maximum > 0 ? maximum : 60)))
        let captureRate = min(ceiling, fps)
        configureEncoder(width, height, captureRate, bitrate,
                         hevc: v2 && ProcessInfo.processInfo.environment["LANLINK_MAC_HEVC"] == "1")
        let capture = SCStream(filter: SCContentFilter(display: display, excludingWindows: []),
                               configuration: configuration(captureRate), delegate: self)
        stream = capture
        try capture.addStreamOutput(self, type: .screen, sampleHandlerQueue: captureQueue)
        try await capture.startCapture()
        FileHandle.standardInput.readabilityHandler = { [weak self] input in
            let data = input.availableData
            if data.isEmpty { exit(0) }
            self?.captureQueue.async { [weak self] in self?.applyCommands(data) }
        }
    }

    private func configureEncoder(_ width: Int32, _ height: Int32, _ captureRate: Int32,
                                  _ bitrate: Int32, hevc: Bool) {
        self.width = width
        self.height = height
        self.hevc = hevc
        longGOP = bitrate > 8_000_000
        fps = captureRate
        requested = fps
        let attributes = [
            kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder as String: true,
            kVTVideoEncoderSpecification_EnableLowLatencyRateControl as String: true,
        ] as CFDictionary
        let output: VTCompressionOutputCallback = { context, _, result, _, sample in
                guard let context, result == 0, let sample, CMSampleBufferDataIsReady(sample) else { return }
                Unmanaged<StreamVideo>.fromOpaque(context).takeUnretainedValue().send(sample)
        }
        func createEncoder(_ specification: CFDictionary) -> OSStatus {
            VTCompressionSessionCreate(allocator: nil, width: width, height: height, codecType: hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
                encoderSpecification: specification, imageBufferAttributes: nil, compressedDataAllocator: nil,
                outputCallback: output, refcon: Unmanaged.passUnretained(self).toOpaque(), compressionSessionOut: &self.encoder)
        }
        var status = hevc
            ? createEncoder([kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder as String: true] as CFDictionary)
            : createEncoder(attributes)
        if status != 0 && !hevc {
            // Older Intel encoders may lack the low-latency selection mode.
            status = createEncoder([kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder as String: true] as CFDictionary)
        }
        guard status == 0, let encoder else { exit(1) }
        let properties: [String: Any] = [
            kVTCompressionPropertyKey_RealTime as String: true,
            kVTCompressionPropertyKey_AllowFrameReordering as String: false,
            kVTCompressionPropertyKey_AverageBitRate as String: NSNumber(value: bitrate),
            kVTCompressionPropertyKey_ExpectedFrameRate as String: NSNumber(value: captureRate),
            // Above the 8 Mbps range key frames are the largest bursts; halve them.
            kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration as String: NSNumber(value: bitrate > 8_000_000 ? 2 : 1),
        ]
        guard VTSessionSetProperties(encoder, propertyDictionary: properties as CFDictionary) == 0 else { exit(1) }
        VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_MaxFrameDelayCount, value: NSNumber(value: 0))
        if hevc {
            VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_HEVC_Main_AutoLevel)
        } else if bitrate > 8_000_000 {
            VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_High_AutoLevel)
        }
        guard VTCompressionSessionPrepareToEncodeFrames(encoder) == 0 else { exit(1) }
    }

    private func configuration(_ rate: Int32) -> SCStreamConfiguration {
        let config = SCStreamConfiguration()
        config.width = Int(width)
        config.height = Int(height)
        config.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        config.minimumFrameInterval = CMTime(value: 1, timescale: rate)
        config.queueDepth = 3
        config.showsCursor = !separatePointer
        return config
    }

    // All capture state lives on captureQueue. Only one configuration may be in flight.
    private func updateRate() {
        guard !updating, fps != requested, let stream else { return }
        let target = requested
        updating = true
        stream.updateConfiguration(configuration(target)) { [weak self] error in
            guard error == nil else { exit(1) }
            self?.captureQueue.async { [weak self] in
                guard let self, let encoder = self.encoder else { return }
                guard VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_ExpectedFrameRate,
                                           value: NSNumber(value: target)) == 0 else { exit(1) }
                self.fps = target
                self.updating = false
                self.updateRate()
            }
        }
    }

    // One-shot timer. A busy desktop never runs an independent refresh loop.
    private func scheduleRefresh() {
        if staticRefresh == nil {
            let timer = DispatchSource.makeTimerSource(queue: captureQueue)
            timer.setEventHandler { [weak self] in
                guard let self, let image = self.lastImage else { return }
                self.settle = min(self.settle + 1, self.intervals.count - 1)
                self.encode(image, at: CMClockGetTime(CMClockGetHostTimeClock()), cached: true)
                self.scheduleRefresh()
            }
            staticRefresh = timer
            timer.resume()
        }
        staticRefresh?.schedule(deadline: .now() + .milliseconds(intervals[settle]))
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) { exit(1) }

    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, let pixels = CMSampleBufferGetImageBuffer(sample),
              let attachment = (CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
                as? [[SCStreamFrameInfo: Any]])?.first,
              let status = attachment[.status] as? Int, status == SCFrameStatus.complete.rawValue else { return }
        lastImage = pixels
        settle = 0
        scheduleRefresh()
        if !forceKey && skip > 0 && skipped < 3 {
            skip -= 1
            skipped += 1
            return
        }
        skipped = 0
        encode(pixels, at: CMSampleBufferGetPresentationTimeStamp(sample), cached: false)
    }

    // Four-byte big-endian words. Legacy bitrate and IDR commands stay unchanged.
    private func applyCommands(_ data: Data) {
        guard let encoder else { return }
        commands.append(data)
        while commands.count >= 4 {
            let word = commands.prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
            commands.removeFirst(4)
            if word == 0 {
                forceKey = true
                skip = 0
            } else if (500_000...30_000_000).contains(word) {
                guard VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_AverageBitRate,
                                           value: NSNumber(value: word)) == 0 else { exit(1) }
                // Preserve the negotiated AVC profile across bitrate changes.
                if longGOP != (word > 8_000_000) {
                    longGOP = word > 8_000_000
                    guard VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration,
                                               value: NSNumber(value: longGOP ? 2 : 1)) == 0 else { exit(1) }
                }
            } else if v2 && word >> 8 == 0x800000 && [20,24,30,60,90,120].contains(word & 255) {
                requested = min(ceiling, Int32(word & 255))
            } else if v2 && word >> 8 == 0x810000 && !forceKey {
                skip = max(skip, min(3, Int(word & 255)))
            }
        }
        updateRate()
        if forceKey, let image = lastImage {
            encode(image, at: CMClockGetTime(CMClockGetHostTimeClock()), cached: true)
            scheduleRefresh()
        }
    }

    private func encode(_ pixels: CVPixelBuffer, at time: CMTime, cached: Bool) {
        guard let encoder else { return }
        let now = DispatchTime.now().uptimeNanoseconds
        let source = time.isNumeric ? CMTimeConvertScale(time, timescale: 1_000_000_000, method: .default).value : Int64(now)
        // A cached IDR can have a newer timestamp than the next pending SCStream callback.
        lastPTS = max(lastPTS + 1, source)
        let pts = CMTime(value: lastPTS, timescale: 1_000_000_000)
        var point: CGPoint?
        if separatePointer, let location = CGEvent(source: nil)?.location {
            let bounds = CGDisplayBounds(CGMainDisplayID())
            if bounds.contains(location) {
                point = CGPoint(x: (location.x - bounds.minX) / bounds.width,
                                y: (location.y - bounds.minY) / bounds.height)
            }
        }
        let stamp = Stamp(received: now, captureUs: cached ? 0 : UInt32(clamping: max(0, Int64(now) - source) / 1000),
                          cached: cached, fps: UInt8(fps), point: point)
        frameLock.lock()
        if stamps.count >= 32, let oldest = stamps.keys.min() { stamps.removeValue(forKey: oldest) }
        stamps[lastPTS] = stamp
        frameLock.unlock()
        let options: CFDictionary? = forceKey
            ? [kVTEncodeFrameOptionKey_ForceKeyFrame as String: true] as CFDictionary : nil
        forceKey = false
        let code = VTCompressionSessionEncodeFrame(encoder, imageBuffer: pixels,
                  presentationTimeStamp: pts, duration: .invalid, frameProperties: options,
                  sourceFrameRefcon: nil, infoFlagsOut: nil)
        if code != 0 { exit(1) }
    }

    private func send(_ sample: CMSampleBuffer) {
        let outputAt = DispatchTime.now().uptimeNanoseconds
        let pts = CMTimeConvertScale(CMSampleBufferGetPresentationTimeStamp(sample),
                                     timescale: 1_000_000_000, method: .default).value
        frameLock.lock()
        let stamp = stamps.removeValue(forKey: pts)
        frameLock.unlock()
        guard let format = CMSampleBufferGetFormatDescription(sample),
              let block = CMSampleBufferGetDataBuffer(sample) else { return }
        let size = CMBlockBufferGetDataLength(block)
        guard size > 0 && size < 4 * 1024 * 1024 else { return }
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
            as? [[String: Any]]
        let key = (attachments?.first?[kCMSampleAttachmentKey_NotSync as String] as? Bool) != true
        var parameterCount = 0
        var nalLength: Int32 = 0
        func parameter(_ index: Int, _ bytes: UnsafeMutablePointer<UnsafePointer<UInt8>?>?,
                       _ count: UnsafeMutablePointer<Int>?) -> OSStatus {
            if hevc {
                return CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: index,
                    parameterSetPointerOut: bytes, parameterSetSizeOut: count,
                    parameterSetCountOut: &parameterCount, nalUnitHeaderLengthOut: &nalLength)
            }
            return CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: index,
                parameterSetPointerOut: bytes, parameterSetSizeOut: count,
                parameterSetCountOut: &parameterCount, nalUnitHeaderLengthOut: &nalLength)
        }
        guard parameter(0, nil, nil) == 0, (1...4).contains(nalLength) else { return }
        var packet = Data(capacity: size + 256)
        func put<T: FixedWidthInteger>(_ value: T) {
            withUnsafeBytes(of: value.bigEndian) { packet.append(contentsOf: $0) }
        }
        put(UInt32(0))
        var flags: UInt8 = key ? 1 : 0
        if v2 {
            flags |= 128
            if hevc { flags |= 4 }
            if stamp?.cached == true { flags |= 8 }
            if stamp?.point != nil { flags |= 2 }
        }
        packet.append(flags)
        if v2 {
            put(UInt16(width))
            put(UInt16(height))
            put(stamp?.captureUs ?? 0)
            put(UInt32(clamping: (outputAt - (stamp?.received ?? outputAt)) / 1000))
            put(UInt16((stamp?.point?.x ?? 0) * CGFloat(width - 1)))
            put(UInt16((stamp?.point?.y ?? 0) * CGFloat(height - 1)))
            packet.append(stamp?.fps ?? 0)
        }
        let prefix: [UInt8] = [0, 0, 0, 1]
        packet.append(contentsOf: prefix)
        packet.append(contentsOf: hevc ? [70, 1, 80] : [9, 240])
        if key {
            for index in 0..<parameterCount {
                var bytes: UnsafePointer<UInt8>?
                var count = 0
                guard parameter(index, &bytes, &count) == 0, let bytes else { return }
                packet.append(contentsOf: prefix)
                packet.append(bytes, count: count)
            }
        }
        // Borrow contiguous AVCC/HVCC NALs for this callback. Only fragmented blocks need scratch storage.
        func appendNALs(_ raw: UnsafeRawBufferPointer) -> Bool {
            var offset = 0
            while offset + Int(nalLength) <= size {
                var count = 0
                for _ in 0..<Int(nalLength) { count = (count << 8) | Int(raw[offset]); offset += 1 }
                guard count > 0 && count <= size - offset, packet.count + count + 4 < 4 * 1024 * 1024 else { return false }
                packet.append(contentsOf: prefix)
                packet.append(raw.baseAddress!.advanced(by: offset).assumingMemoryBound(to: UInt8.self), count: count)
                offset += count
            }
            return offset == size
        }
        var contiguous = 0
        var address: UnsafeMutablePointer<Int8>?
        if CMBlockBufferGetDataPointer(block, atOffset: 0, lengthAtOffsetOut: &contiguous,
                                       totalLengthOut: nil, dataPointerOut: &address) == 0,
           contiguous == size, let address {
            guard withExtendedLifetime(block, { appendNALs(UnsafeRawBufferPointer(start: address, count: size)) }) else { return }
        } else {
            var scratch = Data(count: size)
            let valid = scratch.withUnsafeMutableBytes { (buf: UnsafeMutableRawBufferPointer) in
                CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: size, destination: buf.baseAddress!) == 0
                    && appendNALs(UnsafeRawBufferPointer(buf))
            }
            guard valid else { return }
        }
        let length = UInt32(packet.count - 4).bigEndian
        withUnsafeBytes(of: length) { packet.replaceSubrange(0..<4, with: $0) }
        outputPacket(packet)
    }
}
