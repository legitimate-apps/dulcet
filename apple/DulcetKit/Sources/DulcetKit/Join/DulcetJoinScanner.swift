#if os(iOS)
import AVFoundation
import SwiftUI

/// The camera on Add a Device, once the person has asked for it.
struct DulcetJoinScanner: View {
    let helping: DulcetHelping
    @State private var camera = AVCaptureDevice.authorizationStatus(for: .video)

    var body: some View {
        switch camera {
        case .authorized:
            DulcetQRCamera { text in
                if let ticket = JoinTicket(text) { helping.scan(ticket) } else if JoinTicket.isOurs(text) { helping.unreadable() }
            }
            .aspectRatio(1, contentMode: .fit)
            .listRowInsets(EdgeInsets())
            .accessibilityLabel(DulcetStrings.addDeviceCamera)
        case .notDetermined:
            Button {
                Task { _ = await AVCaptureDevice.requestAccess(for: .video); camera = AVCaptureDevice.authorizationStatus(for: .video) }
            } label: { Label(DulcetStrings.addDeviceScan, systemImage: "qrcode.viewfinder") }
            .accessibilityIdentifier("dulcet.addDevice.scan")
        default:
            Text(DulcetStrings.addDeviceCameraOff).font(.callout).dulcetForeground(.secondaryTextOnControl)
            if let settings = URL(string: UIApplication.openSettingsURLString) { Link(DulcetStrings.openLocalNetworkSettings, destination: settings) }
        }
    }
}

/// Tells what the square codes it sees say.
private struct DulcetQRCamera: UIViewRepresentable {
    let seen: (String) -> Void
    func makeUIView(context: Context) -> Preview { Preview(seen: seen) }
    func updateUIView(_ view: Preview, context: Context) {}
    static func dismantleUIView(_ view: Preview, coordinator: ()) { view.stop() }

    final class Preview: UIView, @preconcurrency AVCaptureMetadataOutputObjectsDelegate {
        private let session = AVCaptureSession(), queue = DispatchQueue(label: "dulcet.join.camera"), seen: (String) -> Void
        private var last = ""
        /// An iPad stands any way up, and the picture follows.
        private var level: AVCaptureDevice.RotationCoordinator?, leveling: NSKeyValueObservation?
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        init(seen: @escaping (String) -> Void) {
            self.seen = seen
            super.init(frame: .zero)
            backgroundColor = .black
            let layer = layer as! AVCaptureVideoPreviewLayer
            layer.session = session; layer.videoGravity = .resizeAspectFill
            guard let camera = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: camera), session.canAddInput(input) else { return }
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            guard session.canAddOutput(output) else { return }
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            if output.availableMetadataObjectTypes.contains(.qr) { output.metadataObjectTypes = [.qr] }
            level = AVCaptureDevice.RotationCoordinator(device: camera, previewLayer: layer)
            leveling = level?.observe(\.videoRotationAngleForHorizonLevelPreview, options: [.initial, .new]) { [weak self] _, _ in
                Task { @MainActor in self?.stayLevel() }
            }
            queue.async { [session] in session.startRunning() }
        }
        required init?(coder: NSCoder) { fatalError("Not from a storyboard") }
        private func stayLevel() {
            guard let angle = level?.videoRotationAngleForHorizonLevelPreview, let line = (layer as? AVCaptureVideoPreviewLayer)?.connection,
                  line.isVideoRotationAngleSupported(angle) else { return }
            line.videoRotationAngle = angle
        }
        func stop() { queue.async { [session] in session.stopRunning() } }
        func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
            guard let text = (objects.first as? AVMetadataMachineReadableCodeObject)?.stringValue, text != last else { return }
            last = text
            seen(text)
        }
    }
}
#endif
