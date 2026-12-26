import AppKit
import Metal
import VideoToolbox

// Build in the same module as the UI and StreamVideo with -D LANLINK_MODEL_TEST.
@main enum MacVideoProbe {
    @MainActor static func main() throws {
        guard let renderer = MacVideoLayer(), let device = renderer.layer.device,
              let queue = device.makeCommandQueue() else { fatalError("Metal unavailable") }
        let desc = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm, width: 1920, height: 1080, mipmapped: false)
        desc.usage = [.shaderRead, .shaderWrite, .renderTarget]
        desc.storageMode = .shared
        let texture = device.makeTexture(descriptor: desc)!
        let worker = MacVideoDecoder()
        let seconds = Int(ProcessInfo.processInfo.environment["LANLINK_MAC_SOAK_SECONDS"] ?? "0") ?? -1
        precondition(seconds == 0 || (4...86400).contains(seconds))
        let modes = [(60,false), (90,true), (120,false), (120,true)]
        for (index, mode) in modes.enumerated() {
            let (hz, hevc) = mode
            let duration = seconds / modes.count + (index < seconds % modes.count ? 1 : 0)
            let count = seconds == 0 ? 48 : hz * duration
            var keys = 0, durations = [UInt64]()
            let began = DispatchTime.now().uptimeNanoseconds
            var last = began, longest: UInt64 = 0, stalls = 0
            try StreamVideo.synthetic(rate: Int32(hz), hevc: hevc, count: count, paced: seconds > 0) { i, packet in
                let n = packet.prefix(4).reduce(0) { ($0 << 8) | Int($1) }
                precondition(n == packet.count-4 && packet[4] & 128 != 0 && packet[21] == hz, "framing")
                precondition((packet[4] & 4 != 0) == hevc && (packet[4] & 8 != 0) == (i == count - 1))
                let key = packet[4] & 1 != 0
                if key { keys += 1 }
                let start = DispatchTime.now().uptimeNanoseconds
                let image = try worker.decodeSync(Data(packet.dropFirst(22)), hevc: hevc,
                                                  key: key, width: 1920, height: 1080)
                let command = queue.makeCommandBuffer()!
                renderer.encode(image, to: texture, on: command)
                command.commit()
                command.waitUntilCompleted()
                let now = DispatchTime.now().uptimeNanoseconds
                if i >= 8 {
                    durations.append(now - start)
                    longest = max(longest, now - last)
                    if now - last > 100_000_000 { stalls += 1 }
                }
                last = now
                precondition(command.status == .completed, "GPU command failed")
                var pixel = [UInt8](repeating:0, count:4)
                pixel.withUnsafeMutableBytes {
                    texture.getBytes($0.baseAddress!, bytesPerRow:4, from:MTLRegionMake2D(310,170,1,1), mipmapLevel:0)
                }
                let expected = (45 + (i % 16) * 10 - 16) * 255 / 219
                precondition(pixel[3] == 255 && abs(Int(pixel[1]) - expected) < 35, "unexpected pixel \(pixel) frame \(i)")
                precondition(abs(Int(pixel[0]) - Int(pixel[2])) < 8)
            }
            precondition(keys >= 2, "missing forced key")
            durations.sort()
            let elapsed = Double(last - began) / 1e9
            let p95 = durations[(durations.count * 95 - 1) / 100] / 1000
            print("PASS VT -> Metal \(hevc ? "HEVC" : "H264") \(hz) Hz configuration: \(count) frames, \(keys) keys, P95 \(p95) us, max gap \(longest/1000) us, >100ms \(stalls), elapsed \(elapsed) s")
            fflush(stdout)
        }
        precondition((try? MacVideoDecoder.split(Data([0,0,1]),hevc:false)) == nil)
        let (_, sample) = try MacVideoDecoder.split(Data([0,0,1,9,240,0,0,1,0x65,10]),hevc:false)
        precondition(sample == Data([0,0,0,2,0x65,10]))
    }
}
