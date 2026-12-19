#if os(macOS) || os(iOS) || os(tvOS)
import CoreGraphics
import Foundation
import ObjectiveC

/// Remembers a yes-or-no answer about a decoded picture for as long as the picture lives.
///
/// The answer is attached to the picture. A table keyed by the picture would keep every picture it
/// had an answer for, at about a megabyte each. Associated objects are safe across threads, and go
/// with the picture, so a later picture at the same address starts without an answer.
enum DulcetImageVerdict {
    static func remembered(on image: CGImage, key: UnsafeRawPointer, measure: () -> Bool) -> Bool {
        if let known = objc_getAssociatedObject(image, key) as? NSNumber { return known.boolValue }
        let verdict = measure()
        objc_setAssociatedObject(image, key, NSNumber(value: verdict), .OBJC_ASSOCIATION_RETAIN)
        return verdict
    }
}
#endif
