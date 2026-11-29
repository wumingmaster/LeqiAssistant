import PhotosUI
import SwiftUI

struct GuidedPanoramaView: View {
    @State private var photos: [PhotosPickerItem] = []
    @State private var result: GuidedPanorama.Result?
    @State private var job: Task<Void, Never>?
    @State private var progress = 0.0
    @State private var status = ""
    @State private var saving = false

    var body: some View {
        List {
            Section {
                PhotosPicker(selection: $photos, maxSelectionCount: GuidedPanorama.shotCount,
                             selectionBehavior: .ordered, matching: .images, preferredItemEncoding: .current) {
                    Label("按顺序选择 13 张照片", systemImage: "photo.on.rectangle.angled")
                }
                .disabled(job != nil || saving)
                if !photos.isEmpty { Text("已选 \(photos.count) / 13 张").foregroundStyle(.secondary) }
                Button("拼接并检查首尾", systemImage: "globe", action: stitch)
                    .disabled(photos.count != GuidedPanorama.shotCount || job != nil || saving)
                if job != nil {
                    ProgressView("正在校对照片…", value: progress)
                    Button("取消") { job?.cancel() }
                }
                if !status.isEmpty { Text(status).foregroundStyle(.secondary) }
            } footer: {
                Text("在眼镜上拍完后，先把这一组照片同步到手机相册。按拍摄顺序选中 13 张，最后一张是回到起点的照片。")
            }
            if let result, let image = UIImage(data: result.jpeg) {
                Section {
                    PanoramaBandPreview(image: image)
                        .frame(height: 260)
                        .accessibilityLabel("水平 360 度全景预览")
                    Text("左右拖动查看闭环 · 垂直覆盖约 \(result.verticalDegrees)°")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Button("保存水平全景图", systemImage: "square.and.arrow.down") {
                        saving = true
                        Task {
                            status = await CameraLabExport.save(photo: result.jpeg)
                            saving = false
                        }
                    }
                    .disabled(saving)
                }
            }
        }
        .navigationTitle("球形全景 · 水平一圈")
        .navigationBarTitleDisplayMode(.inline)
        .onDisappear { job?.cancel() }
    }

    private func stitch() {
        let selection = photos
        status = ""
        result = nil
        progress = 0
        job = Task {
            defer { job = nil }
            let worker = Task.detached(priority: .userInitiated) {
                var images: [CGImage] = []
                for (index, pick) in selection.enumerated() {
                    try Task.checkCancellation()
                    guard let photo = try await pick.loadTransferable(type: ImportedCameraPhoto.self) else {
                        throw GuidedPanorama.Failure.unreadable(index + 1)
                    }
                    images.append(try GuidedPanorama.decode(photo.data, index: index + 1))
                    await MainActor.run { progress = 0.25 * Double(index + 1) / Double(selection.count) }
                }
                return try await GuidedPanorama().make(images) { value in
                    await MainActor.run { progress = 0.25 + 0.75 * value }
                }
            }
            do {
                let stitched = try await withTaskCancellationHandler {
                    try await worker.value
                } onCancel: {
                    worker.cancel()
                }
                try Task.checkCancellation()
                result = stitched
                status = "首尾匹配通过。"
            } catch is CancellationError {
            } catch {
                if !Task.isCancelled { status = error.localizedDescription }
            }
        }
    }
}

private struct PanoramaBandPreview: View {
    let image: UIImage
    @State private var position: CGFloat = 0
    @GestureState private var drag: CGFloat = 0

    var body: some View {
        GeometryReader { geometry in
            Canvas { context, size in
                let width = size.height * image.size.width / image.size.height
                let normalized = (position + drag / width).truncatingRemainder(dividingBy: 1)
                let origin = (normalized > 0 ? normalized - 1 : normalized) * width
                let picture = context.resolve(Image(uiImage: image))
                for index in 0 ... Int(ceil(size.width / width)) + 1 {
                    context.draw(picture, in: CGRect(x: origin + CGFloat(index) * width, y: 0,
                                                     width: width, height: size.height))
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 5)
                .updating($drag) { value, state, _ in state = value.translation.width }
                .onEnded { value in
                    let width = geometry.size.height * image.size.width / image.size.height
                    position = (position + value.translation.width / width).truncatingRemainder(dividingBy: 1)
                })
        }
        .clipped()
    }
}
