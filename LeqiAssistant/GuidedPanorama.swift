import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

nonisolated struct GuidedPanorama {
    static let shotCount = 13

    struct Result: Sendable {
        let jpeg: Data
        let seamPixels: Int
        let verticalDegrees: Int
    }

    enum Failure: LocalizedError {
        case unreadable(Int), shape, noMatch(Int), openSeam, motion, coverage

        var errorDescription: String? {
            switch self {
            case .unreadable(let index): return "第 \(index) 张读不到，请重新选择原片。"
            case .shape: return "本组照片的方向或尺寸不同，请选择同一次拍摄的 13 张原片。"
            case .noMatch(let index): return "第 \(index) 张和第 \(index + 1) 张无法对齐，请检查选择顺序和重叠画面。"
            case .openSeam: return "首尾没能对齐。最后一张应回到第一张的朝向，并拍到同一地标。"
            case .motion: return "相邻照片的转向或角度不一致，请按拍摄顺序选择 13 张照片。"
            case .coverage: return "这一圈覆盖不完整。请按准星拍满一圈，并让第一张和最后一张有重叠。"
            }
        }
    }

    private struct Raster {
        let width: Int
        let height: Int
        let bytes: [UInt8]

        init?(_ image: CGImage) {
            width = image.width
            height = image.height
            var bytes = [UInt8](repeating: 0, count: width * height * 4)
            let w = width, h = height
            let drawn = bytes.withUnsafeMutableBytes { buffer -> Bool in
                guard let context = CGContext(data: buffer.baseAddress, width: w, height: h, bitsPerComponent: 8,
                    bytesPerRow: w * 4, space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
                context.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
                return true
            }
            guard drawn else { return nil }
            self.bytes = bytes
        }

        func pixel(x: Float, y: Float) -> SIMD3<Float> {
            let xi = Int(x), yi = Int(y)
            let offset = (yi * width + xi) * 4
            let horizontal = x - Float(xi), vertical = y - Float(yi)
            func color(at index: Int) -> SIMD3<Float> {
                SIMD3(Float(bytes[index]), Float(bytes[index + 1]), Float(bytes[index + 2]))
            }
            let top = color(at: offset) * (1 - horizontal) + color(at: offset + 4) * horizontal
            let bottomOffset = offset + width * 4
            let bottom = color(at: bottomOffset) * (1 - horizontal) + color(at: bottomOffset + 4) * horizontal
            return top * (1 - vertical) + bottom * vertical
        }
    }

    private struct ColumnSample {
        let frame: Int
        let sourceX: Float
        let inverseCosine: Float
        let weight: Float
    }

    static func decode(_ data: Data, index: Int) throws -> CGImage {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 1280
        ]
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        else { throw Failure.unreadable(index) }
        return image
    }

    func make(_ images: [CGImage], progress: @Sendable (Double) async -> Void = { _ in }) async throws -> Result {
        guard images.count == Self.shotCount, let first = images.first else { throw Failure.shape }
        let w = Float(first.width), h = Float(first.height)
        guard images.allSatisfy({ $0.width == first.width && $0.height == first.height }) else { throw Failure.shape }
        let registration = VideoPanorama()
        guard let seam = registration.matchedDisplacement(from: first, to: images[12]),
              abs(seam.x) <= w * 0.15, abs(seam.y) <= h * 0.12 else { throw Failure.openSeam }

        let loop = try GuidedPanoramaRegistration().match(images)
        await progress(0.5)
        let sum = loop.matches.reduce(Float(0)) { $0 + $1.angle }
        guard abs(abs(sum) - 2 * .pi) < .pi / 5 else { throw Failure.motion }
        let focal = loop.focal
        let correction = 2 * Float.pi / abs(sum)
        let drift = loop.matches.reduce(Float(0)) { $0 + $1.shiftY } - seam.y
        var headings: [Float] = [0]
        var vertical: [Float] = [0]
        for index in 0 ..< 11 {
            headings.append(headings[index] + loop.matches[index].angle * correction)
            vertical.append(vertical[index] + loop.matches[index].shiftY - drift / 12)
        }
        let sourceImages = images.dropLast()
        let rasters = sourceImages.compactMap(Raster.init)
        guard rasters.count == 12 else { throw Failure.shape }

        let outputWidth = min(4800, Int((2 * .pi * focal).rounded()))
        let radiansPerPixel = 2 * Float.pi / Float(outputWidth)
        let cx = (w - 1) / 2, cy = (h - 1) / 2
        let columns: [[ColumnSample]] = (0 ..< outputWidth).map { column in
            let theta = (Float(column) + 0.5) * radiansPerPixel
            return headings.enumerated().compactMap { index, heading in
                let delta = atan2(sin(theta - heading), cos(theta - heading))
                let cosine = cos(delta)
                guard cosine > 0 else { return nil }
                let x = cx + focal * tan(delta)
                let edge = min(x, w - 1 - x)
                guard edge > 1 else { return nil }
                return ColumnSample(frame: index, sourceX: x, inverseCosine: 1 / cosine,
                                    weight: min(1, edge / (w * 0.22)))
            }
        }
        guard columns.allSatisfy({ !$0.isEmpty }) else { throw Failure.coverage }
        // Determine the band covered at every longitude, including at the seam.
        let bottom = columns.map { column in
            column.map { (-cy + vertical[$0.frame] + 2) / $0.inverseCosine }.min() ?? 0
        }.max() ?? 0
        let top = columns.map { column in
            column.map { (cy + vertical[$0.frame] - 2) / $0.inverseCosine }.max() ?? 0
        }.min() ?? 0
        let pitch = min(atan(top / focal), atan(-bottom / focal), .pi / 3)
        guard pitch > 0.12 else { throw Failure.coverage }
        let outputHeight = Int(floor(2 * pitch / radiansPerPixel))
        var bytes = [UInt8](repeating: 255, count: outputWidth * outputHeight * 4)
        for y in 0 ..< outputHeight {
            if y.isMultiple(of: 32) {
                try Task.checkCancellation()
                await progress(0.5 + 0.48 * Double(y) / Double(outputHeight))
            }
            let latitude = (Float(outputHeight) / 2 - Float(y) - 0.5) * radiansPerPixel
            let elevation = focal * tan(latitude)
            for (x, column) in columns.enumerated() {
                var value = SIMD3<Float>.zero
                var total: Float = 0
                for sample in column {
                    let sourceY = cy - (elevation * sample.inverseCosine - vertical[sample.frame])
                    let edge = min(sourceY, h - 1 - sourceY)
                    guard edge >= 1 else { continue }
                    let weight = sample.weight * min(1, edge / (h * 0.12))
                    value += rasters[sample.frame].pixel(x: sample.sourceX, y: sourceY) * weight
                    total += weight
                }
                guard total > 0 else { throw Failure.coverage }
                let index = (y * outputWidth + x) * 4
                for channel in 0 ..< 3 {
                    bytes[index + channel] = UInt8(clamping: Int((value[channel] / total).rounded()))
                }
            }
        }
        guard let provider = CGDataProvider(data: Data(bytes) as CFData),
              let image = CGImage(width: outputWidth, height: outputHeight, bitsPerComponent: 8, bitsPerPixel: 32,
                bytesPerRow: outputWidth * 4, space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue), provider: provider, decode: nil,
                shouldInterpolate: true, intent: .defaultIntent) else { throw Failure.coverage }
        let buffer = NSMutableData()
        guard let output = CGImageDestinationCreateWithData(buffer, UTType.jpeg.identifier as CFString, 1, nil) else {
            throw Failure.coverage
        }
        CGImageDestinationAddImage(output, image, [kCGImageDestinationLossyCompressionQuality: 0.94] as CFDictionary)
        guard CGImageDestinationFinalize(output) else { throw Failure.coverage }
        await progress(1)
        return Result(jpeg: buffer as Data, seamPixels: Int(hypot(seam.x, seam.y).rounded()),
                      verticalDegrees: Int((Float(outputHeight) * radiansPerPixel * 180 / .pi).rounded()))
    }
}
