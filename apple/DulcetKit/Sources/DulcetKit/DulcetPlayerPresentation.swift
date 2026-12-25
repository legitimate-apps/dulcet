#if os(iOS)
import SwiftUI
import UIKit
import UIKit.UIGestureRecognizerSubclass

/// Public sheet and zoom transitions don't expose interactive *presentation* progress from an
/// external mini-player pan (UIKit's zoom transition is interactive only on dismissal, through
/// its own gesture). This bridge keeps UIKit's modal lifecycle and native spring animations, and
/// gives the opening and closing pans a single owner on every window size.
///
/// The player grows out of the mini player and shrinks back into it: the window-sized player is
/// revealed through a rounded mask that travels between the mini player's capsule and the whole
/// window, while a copy of the cover travels between the two artwork frames. The player's own
/// content stays hidden while the cover is in flight and fades in once it lands
/// (``DulcetPlayerMorph``). Every piece is a UIKit animation in the transition's container, so
/// UIKit's percent-driven controller scrubs the opening with the finger.
///
/// Pulled down, the open player follows the finger whole, as Music's does, and nothing is dismissed
/// yet: let go far enough down it shrinks into the mini player from there, else it springs back.
@MainActor
final class DulcetPlayerTransition: NSObject, ObservableObject, UIViewControllerTransitioningDelegate, UIGestureRecognizerDelegate {
    weak var presenter: UIViewController?
    /// What the player's SwiftUI content reads to stand aside while the cover is in flight.
    let morph = DulcetPlayerMorph()
    /// The playing track's cover at the best size already decoded, for the travelling copy.
    var artworkImage: () -> CGImage? = { nil }
    @Published private var player: DulcetPlayerHost?
    var isPresented: Bool { player != nil }
    private var regions = NSHashTable<DulcetPlayerGestureRegion>.weakObjects()
    private weak var sourceWindow: UIWindow?
    private var sourcePan: DulcetPlayerPan?
    private var transition: DulcetPlayerAnimator?
    private var interaction: UIPercentDrivenInteractiveTransition?
    private var openWhenAttached = false
    private var closeAfterOpening = false
    private var interactionTravel: CGFloat = 1
    /// How far down the finger holds the open player, and where it held it when this pull began.
    private var pulled: CGFloat = 0
    private var pullBase: CGFloat = 0
    private var isPulling = false
    private weak var dismissalScrollView: UIScrollView?
    private var scrollWasEnabled = true
    private var content: () -> AnyView = { AnyView(EmptyView()) }

    func invalidate() {
        if let sourcePan { sourceWindow?.removeGestureRecognizer(sourcePan) }
        sourcePan = nil
        sourceWindow = nil
        dismissalScrollView?.isScrollEnabled = scrollWasEnabled
        dismissalScrollView = nil
        player?.presentingViewController?.dismiss(animated: false)
        player = nil
        openWhenAttached = false
        closeAfterOpening = false
        presenter = nil
        transition = nil
        interaction = nil
        content = { AnyView(EmptyView()) }
        artworkImage = { nil }
        morph.setContentHidden(false, fade: nil)
    }

    func register(_ region: DulcetPlayerGestureRegion) {
        regions.add(region)
        guard region.role == .source, let window = region.window, sourceWindow !== window else { return }
        if let sourcePan { sourceWindow?.removeGestureRecognizer(sourcePan) }
        let pan = DulcetPlayerPan(target: self, action: #selector(openPan(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        window.addGestureRecognizer(pan)
        sourcePan = pan
        sourceWindow = window
    }

    func updateContent(_ content: @escaping () -> AnyView) {
        self.content = content
        player?.rootView = content()
    }

    func close() {
        openWhenAttached = false
        guard let player, !player.isBeingDismissed else { return }
        if let transition {
            closeAfterOpening = transition.presenting
            return
        }
        dismiss(player, velocity: 0)
    }

    private func dismiss(_ player: DulcetPlayerHost, velocity: CGFloat) {
        // It can close under the finger, too, when the queue is over.
        isPulling = false
        beginTransition(presenting: false, interactive: false)
        transition?.pulled = pulled
        transition?.pullVelocity = velocity
        pulled = 0
        player.presentingViewController?.dismiss(animated: true)
    }

    func open(interactive: Bool = false) {
        guard player == nil else {
            DulcetUIProofMarkers.record("player-open:already-open")
            return
        }
        guard let presenter, presenter.view.window != nil else {
            // A restored Now Playing destination can arrive before the shell is in its window.
            openWhenAttached = !interactive
            DulcetUIProofMarkers.record("player-open:presenter-unavailable")
            return
        }
        openWhenAttached = false
        var owner = presenter
        while let parent = owner.parent { owner = parent }
        guard owner.presentedViewController == nil else {
            DulcetUIProofMarkers.record("player-open:modal-busy")
            return
        }
        let host = DulcetPlayerHost(rootView: content())
        host.modalPresentationStyle = .custom
        host.transitioningDelegate = self
        host.view.backgroundColor = .clear
        host.view.accessibilityViewIsModal = true
        let pan = DulcetPlayerPan(target: self, action: #selector(closePan(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        host.view.addGestureRecognizer(pan)
        player = host
        beginTransition(presenting: true, interactive: interactive)
        owner.present(host, animated: true)
    }

    func presenterDidAppear() {
        if openWhenAttached { open() }
    }

    private func beginTransition(presenting: Bool, interactive: Bool) {
        player?.fillsWindow = false
        interaction = interactive ? UIPercentDrivenInteractiveTransition() : nil
        interaction?.completionCurve = .easeOut
        let window = sourceWindow ?? player?.view.window ?? presenter?.view.window
        let height = max(1, window?.bounds.height ?? 1)
        let sourceTop = regions.allObjects.first(where: { $0.role == .source && $0.window === window && $0.isVisible })
            .map { $0.convert($0.bounds, to: window).minY } ?? height
        // The emerging surface starts at the mini-player, so there is no window-bottom gap
        // before it follows the finger. Without a bar to land in, a dismissal slides fully offscreen.
        interactionTravel = presenting ? min(height, max(1, sourceTop)) : height
        let animator = DulcetPlayerAnimator(presenting: presenting, interactive: interactive, travel: interactionTravel)
        animator.morph = morph
        animator.geometry = { [weak self] playerView in self?.morphGeometry(playerView: playerView) }
        transition = animator
    }

    /// UIKit reports these completions even when a dismissal was initiated outside our animator.
    /// A sheet covering the player has its own presentation controller and cannot clear this host.
    private func transitionEnded(for host: UIViewController, presenting: Bool, completed: Bool) {
        guard player === host else { return }
        transition = nil
        interaction = nil
        dismissalScrollView?.isScrollEnabled = scrollWasEnabled
        dismissalScrollView = nil
        let shouldClose = closeAfterOpening
        closeAfterOpening = false
        let playerRemains = presenting ? completed : !completed
        if !playerRemains {
            player = nil
        } else if presenting && shouldClose {
            close()
        } else {
            player?.fillsWindow = true
        }
    }

    private func placed(_ role: DulcetPlayerGestureRegion.Role, in window: UIWindow?) -> [DulcetPlayerGestureRegion] {
        regions.allObjects.filter { $0.role == role && $0.window != nil && $0.window === window && $0.isPlaced }
    }

    /// The frames the morph travels between, in the player view's coordinates, or nil when the
    /// mini player is not on screen to grow from or shrink into.
    private func morphGeometry(playerView: UIView) -> DulcetPlayerMorphGeometry? {
        guard let window = playerView.window else { return nil }
        let outside = { (region: DulcetPlayerGestureRegion) in !region.isDescendant(of: playerView) }
        guard let bar = placed(.miniBar, in: window).first(where: outside)
            .map({ $0.convert($0.bounds, to: playerView) }),
            !bar.isEmpty, playerView.bounds.intersects(bar) else { return nil }
        let miniArt = placed(.miniArtwork, in: window).first(where: outside)
            .map { $0.convert($0.bounds, to: playerView) }
        // The largest cover on the player: the stacked cover, or the lyrics header's small one.
        let playerArt = placed(.playerArtwork, in: window)
            .filter { $0.isDescendant(of: playerView) }
            .map { $0.convert($0.bounds, to: playerView) }
            .filter { !$0.isEmpty && playerView.bounds.intersects($0) }
            .max { $0.width * $0.height < $1.width * $1.height }
        let image = artworkImage()
        return DulcetPlayerMorphGeometry(
            bar: bar,
            artwork: miniArt.flatMap { mini in playerArt.map { (mini: mini, player: $0) } },
            image: image
        )
    }

    @objc private func openPan(_ pan: DulcetPlayerPan) {
        if pan.state == .began { open(interactive: true) }
        drive(pan)
    }

    @objc private func closePan(_ pan: DulcetPlayerPan) {
        guard let player, let view = player.view else { return }
        if pan.state == .began, transition == nil, !player.isBeingDismissed {
            if let scroll = dismissalScrollView {
                scrollWasEnabled = scroll.isScrollEnabled
                scroll.isScrollEnabled = false
            }
            isPulling = true
            player.fillsWindow = false
            // Caught again while springing back, it goes on from where it is.
            pullBase = view.layer.presentation()?.sublayerTransform.m42 ?? 0
            if view.mask == nil {
                let mask = UIView(frame: view.bounds)
                mask.backgroundColor = .black
                mask.layer.cornerCurve = .continuous
                mask.layer.cornerRadius = DulcetPlayerAnimator.filledRadius(view)
                view.mask = mask
            }
            UIView.animate(withDuration: 0.15) { view.mask?.layer.cornerRadius = DulcetPlayerAnimator.heldRadius(view) }
        }
        guard isPulling else { return }
        let distance = pullBase + pan.verticalTravel
        pull(view, to: distance < 0 ? distance / (1 + abs(distance) / 80) : distance)
        guard pan.state == .ended || pan.state == .cancelled || pan.state == .failed else { return }
        isPulling = false
        let velocity = pan.releaseVelocity
        let finish = pan.state == .ended && Self.closesPull(distance: distance, velocity: velocity, height: view.bounds.height)
        DulcetPlayerFrameProbe.event("release presenting=false distance=\(distance) velocity=\(velocity) finish=\(finish)")
        if finish {
            dismiss(player, velocity: velocity)
        } else {
            springBack(player, view: view)
        }
    }

    /// Moves what the player draws, not its view: a moved view's safe area changes, and its layout with it.
    /// The mask moves along.
    private func pull(_ view: UIView, to distance: CGFloat) {
        pulled = distance
        view.layer.sublayerTransform = CATransform3DMakeTranslation(0, distance, 0)
    }

    private func springBack(_ player: DulcetPlayerHost, view: UIView) {
        UIView.animate(withDuration: 0.4, delay: 0, usingSpringWithDamping: 0.9, initialSpringVelocity: 0,
                       options: [.allowUserInteraction, .beginFromCurrentState]) {
            self.pull(view, to: 0)
            view.mask?.layer.cornerRadius = DulcetPlayerAnimator.filledRadius(view)
        } completion: { [weak self, weak player] _ in
            // Caught again, or closing: whoever has it now tidies up.
            guard let self, let player, self.player === player, !self.isPulling, self.transition == nil else { return }
            view.mask = nil
            player.fillsWindow = true
        }
        dismissalScrollView?.isScrollEnabled = scrollWasEnabled
        dismissalScrollView = nil
    }

    private func drive(_ pan: DulcetPlayerPan) {
        guard let transition, transition.interactive, transition.presenting else { return }
        let distance = -pan.verticalTravel
        let velocity = -pan.releaseVelocity
        let travel = interactionTravel
        interaction?.update(min(1, max(0, distance / travel)))
        transition.updateRubber(distance: distance, travel: travel)
        if pan.state == .ended || pan.state == .cancelled || pan.state == .failed {
            transition.returnRubber()
            let finish = pan.state == .ended
                && Self.commitsPan(distance: distance, velocity: velocity, travel: travel)
            DulcetPlayerFrameProbe.event("release presenting=true distance=\(distance) velocity=\(velocity) finish=\(finish)")
            // Native percent-driven completion owns both finishing and cancellation. Faster
            // release velocities shorten the remaining animation without a second transition.
            interaction?.completionSpeed = min(2, max(1, velocity / travel))
            if finish { interaction?.finish() } else { interaction?.cancel() }
        }
    }

    static func commitsPan(distance: CGFloat, velocity: CGFloat, travel: CGFloat) -> Bool {
        // Require some travel in the intended direction before a high release speed can open the player.
        guard distance >= 24 else { return false }
        return distance + velocity * 0.18 >= travel * 0.25 || velocity >= 550
    }

    /// A pull closes the player from about half the window, or with a flick. Short of that it was a look underneath.
    static func closesPull(distance: CGFloat, velocity: CGFloat, height: CGFloat) -> Bool {
        guard distance >= 24 else { return false }
        return distance + velocity * 0.18 >= height * 0.5 || velocity >= 800
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        guard let window = touch.view?.window else { return false }
        let location = touch.location(in: window)
        if gestureRecognizer === sourcePan {
            return player == nil && regions.allObjects.contains {
                $0.role == .source && $0.window === window && $0.isVisible
                    && $0.convert($0.bounds, to: window).contains(location)
            }
        }
        dismissalScrollView = nil
        // SwiftUI's custom scrubber isn't a UISlider. Explicit regions protect its entire touch
        // sequence, including a diagonal drag that leaves the region after touch-down.
        if regions.allObjects.contains(where: {
            $0.role == .protected && $0.window === window && $0.isVisible && $0.convert($0.bounds, to: window).contains(location)
        }) { return false }
        var view = touch.view
        while let current = view {
            if current is UISlider { return false }
            if let scroll = current as? UIScrollView {
                // The main player's content can scroll at large text sizes. Its downward
                // drag still dismisses at any offset; freeze that scroll during the pan so
                // the content and modal cannot move together. Lyrics/queue are excluded above.
                dismissalScrollView = scroll
            }
            view = current.superview
        }
        return true
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        guard let pan = gestureRecognizer as? UIPanGestureRecognizer else { return false }
        let velocity = pan.velocity(in: pan.view)
        guard transition == nil else { return false }
        let direction: CGFloat = gestureRecognizer === sourcePan ? -1 : 1
        return velocity.y * direction > 0 && abs(velocity.y) > abs(velocity.x)
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                           shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
        // The cover's horizontal next/previous gesture and fitted player ScrollView keep their
        // own recognition. Direction arbitration above ensures they cannot start dismissal.
        true
    }

    func presentationController(forPresented presented: UIViewController, presenting: UIViewController?, source: UIViewController)
        -> UIPresentationController? {
        let controller = DulcetPlayerWindowPresentation(presentedViewController: presented, presenting: presenting)
        controller.onEnd = { [weak self, weak presented] opening, completed in
            guard let presented else { return }
            self?.transitionEnded(for: presented, presenting: opening, completed: completed)
        }
        return controller
    }

    func animationController(forPresented presented: UIViewController, presenting: UIViewController,
                             source: UIViewController) -> (any UIViewControllerAnimatedTransitioning)? { transition }
    func animationController(forDismissed dismissed: UIViewController) -> (any UIViewControllerAnimatedTransitioning)? { transition }
    func interactionControllerForPresentation(using animator: any UIViewControllerAnimatedTransitioning)
        -> (any UIViewControllerInteractiveTransitioning)? { interaction }
    func interactionControllerForDismissal(using animator: any UIViewControllerAnimatedTransitioning)
        -> (any UIViewControllerInteractiveTransitioning)? { interaction }
}

/// Retain pre-recognition travel. A short flick can cross UIKit's recognition threshold
/// on its last move, leaving almost no reported pan translation.
@MainActor
private final class DulcetPlayerPan: UIPanGestureRecognizer {
    private var startY: CGFloat?
    private var lastMove: (y: CGFloat, time: TimeInterval)?
    private var lastVelocity: CGFloat = 0
    private var releaseTime: TimeInterval?

    var verticalTravel: CGFloat {
        guard let startY, let lastMove else { return 0 }
        return lastMove.y - startY
    }

    var releaseVelocity: CGFloat {
        guard let releaseTime, let lastMove, releaseTime - lastMove.time < 0.1 else { return 0 }
        return lastVelocity
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        if startY == nil, let touch = touches.first {
            let y = touch.location(in: nil).y
            startY = y
            lastMove = (y, touch.timestamp)
        }
        super.touchesBegan(touches, with: event)
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch = touches.first { recordMovement(touch) }
        super.touchesMoved(touches, with: event)
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch = touches.first {
            recordMovement(touch)
            releaseTime = touch.timestamp
        }
        super.touchesEnded(touches, with: event)
    }

    override func reset() {
        super.reset()
        startY = nil
        lastMove = nil
        lastVelocity = 0
        releaseTime = nil
    }

    private func recordMovement(_ touch: UITouch) {
        guard let lastMove else { return }
        let y = touch.location(in: nil).y
        let distance = y - lastMove.y
        let elapsed = touch.timestamp - lastMove.time
        guard abs(distance) > 0.5, elapsed > 0 else { return }
        lastVelocity = distance / elapsed
        self.lastMove = (y, touch.timestamp)
    }
}

/// The player's page is dark in light and dark appearance alike, so the status bar over it is
/// always light. A custom presentation leaves the status bar to the controller behind it unless the
/// presented one asks for it, and the shell behind leaves the choice to the system, which judged the
/// player's colours by itself: black over a mid-tone cover, and black over the leading half alone
/// beside an open iPad sidebar (OBSERVED on iOS 27.0).
final class DulcetPlayerHost: UIHostingController<AnyView> {
    /// While the player grows or shrinks, the page behind it still shows at the top of the window
    /// and the system goes on choosing.
    var fillsWindow = false {
        didSet {
            guard fillsWindow != oldValue else { return }
            UIView.animate(withDuration: 0.2) { self.setNeedsStatusBarAppearanceUpdate() }
        }
    }

    override init(rootView: AnyView) {
        super.init(rootView: rootView)
        modalPresentationCapturesStatusBarAppearance = true
        // Nothing is typed here. Opened after a search on an iPad since turned, it kept room for the
        // keyboard that had gone (OBSERVED on iPadOS 27.0).
        safeAreaRegions = .container
    }

    @available(*, unavailable)
    required dynamic init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override var preferredStatusBarStyle: UIStatusBarStyle { fillsWindow ? .lightContent : .default }
    /// The navigation stack inside would answer for its own bar.
    override var childForStatusBarStyle: UIViewController? { nil }
}

@MainActor
private final class DulcetPlayerWindowPresentation: UIPresentationController {
    var onEnd: ((Bool, Bool) -> Void)?

    override func presentationTransitionDidEnd(_ completed: Bool) {
        super.presentationTransitionDidEnd(completed)
        onEnd?(true, completed)
    }

    override func dismissalTransitionDidEnd(_ completed: Bool) {
        super.dismissalTransitionDidEnd(completed)
        onEnd?(false, completed)
    }

    override var frameOfPresentedViewInContainerView: CGRect { containerView?.bounds ?? .zero }
    override func containerViewWillLayoutSubviews() {
        super.containerViewWillLayoutSubviews()
        // Keep the same hosting controller when rotating or resizing the window.
        guard presentedView?.transform.isIdentity == true else { return }
        presentedView?.bounds.size = frameOfPresentedViewInContainerView.size
        presentedView?.center = CGPoint(x: frameOfPresentedViewInContainerView.midX,
                                       y: frameOfPresentedViewInContainerView.midY)
    }
}

/// What the player's SwiftUI content reads while the morph runs. Its own cover, title and controls
/// stand aside -- its backdrop stays -- while the travelling cover is in flight, and come back
/// once it lands.
@MainActor
@Observable
final class DulcetPlayerMorph {
    var contentHidden = false
    /// How the next change of ``contentHidden`` fades: nil hides at once (the opening player is
    /// still transparent), and only the content's opacity animates, never its layout.
    var fade: Animation?

    func setContentHidden(_ hidden: Bool, fade: Animation?) {
        self.fade = fade
        contentHidden = hidden
    }
}

/// The frames the morph travels between, in the player view's coordinates.
struct DulcetPlayerMorphGeometry {
    /// The mini player's capsule: where the player grows from and shrinks back into.
    let bar: CGRect
    /// The mini player's cover and the player's cover, when both are laid out.
    let artwork: (mini: CGRect, player: CGRect)?
    let image: CGImage?
}

/// UIKit owns the transition context and accessibility presentation. Finger updates are applied
/// by UIKit's percent-driven controller; release velocity selects completion and its speed.
@MainActor
private final class DulcetPlayerAnimator: NSObject, UIViewControllerAnimatedTransitioning {
    let presenting: Bool
    let interactive: Bool
    private var movingView: UIView?
    private var travel: CGFloat = 1
    var morph: DulcetPlayerMorph?
    var geometry: (UIView) -> DulcetPlayerMorphGeometry? = { _ in nil }
    private let reduceMotion = UIAccessibility.isReduceMotionEnabled
    /// How far down the finger let go of the player, and how fast.
    var pulled: CGFloat = 0
    var pullVelocity: CGFloat = 0
    /// Inside the phone display's own rounding, so taking the mask off the resting player changes
    /// nothing visible; square on displays with small corners.
    static func filledRadius(_ view: UIView) -> CGFloat {
        view.traitCollection.userInterfaceIdiom == .phone ? 36 : 0
    }
    /// Its corners in the finger's hold, on every device.
    static func heldRadius(_ view: UIView) -> CGFloat { max(filledRadius(view), 24) }

    /// The share of the motion over which the player fades in over the mini player as it starts
    /// to grow, or fades out into it as it finishes shrinking.
    static let crossfadeShare = 0.3
    /// How long the player's own content takes to arrive once the cover has landed.
    static let contentArrival: Animation = .easeOut(duration: 0.22)

    init(presenting: Bool, interactive: Bool, travel: CGFloat) {
        self.presenting = presenting
        self.interactive = interactive
        self.travel = travel
    }

    func transitionDuration(using context: (any UIViewControllerContextTransitioning)?) -> TimeInterval {
        reduceMotion ? 0.2 : 0.44
    }

    func animateTransition(using context: any UIViewControllerContextTransitioning) {
        let key: UITransitionContextViewControllerKey = presenting ? .to : .from
        guard let controller = context.viewController(forKey: key) else { preconditionFailure("Player transition missing controller") }
        let view = context.view(forKey: presenting ? .to : .from) ?? controller.view!
        movingView = view
        if presenting {
            view.frame = context.finalFrame(for: controller)
            context.containerView.addSubview(view)
        }
        travel = max(1, min(travel, context.containerView.bounds.height))
        if !reduceMotion {
            view.layoutIfNeeded()
            // Measured at rest: the pull is added to the cover's frame where it is used.
            let held = view.layer.sublayerTransform
            view.layer.sublayerTransform = CATransform3DIdentity
            let measured = geometry(view)
            view.layer.sublayerTransform = held
            if let geometry = measured {
                morph(view, geometry: geometry, context: context)
                return
            }
        }
        slide(view, context: context)
    }

    /// The player grows out of the mini player's capsule, or shrinks back into it, while a copy
    /// of the cover travels between the two covers' frames.
    private func morph(_ view: UIView, geometry: DulcetPlayerMorphGeometry, context: any UIViewControllerContextTransitioning) {
        let duration = transitionDuration(using: context)
        let bounds = view.bounds
        let barRadius = geometry.bar.height / 2
        let filledRadius = Self.filledRadius(view)
        let mask = UIView(frame: presenting ? geometry.bar : bounds)
        mask.backgroundColor = .black
        mask.layer.cornerCurve = .continuous
        mask.layer.cornerRadius = presenting ? barRadius : pulled > 0 ? Self.heldRadius(view) : filledRadius
        view.mask = mask

        var flyer: UIImageView?
        if let artwork = geometry.artwork, let image = geometry.image {
            let copy = UIImageView(image: UIImage(cgImage: image))
            copy.contentMode = .scaleAspectFill
            copy.clipsToBounds = true
            copy.layer.cornerCurve = .continuous
            let start = presenting ? artwork.mini : artwork.player.offsetBy(dx: 0, dy: pulled)
            copy.frame = view.convert(start, to: context.containerView)
            copy.layer.cornerRadius = DulcetMetrics.artworkCornerRadius(forSize: start.width)
            copy.isAccessibilityElement = false
            context.containerView.addSubview(copy)
            flyer = copy
        }
        // The player's own cover and controls stand aside while the copy is in flight. Opening,
        // the player is still transparent here; closing, the copy covers the cover exactly, so
        // the controls fade while the cover seems to lift off.
        if flyer != nil || presenting {
            morph?.setContentHidden(true, fade: presenting ? nil : .easeIn(duration: 0.14))
        }
        if presenting { view.alpha = 0 }

        let artworkTarget = geometry.artwork.map { presenting ? $0.player : $0.mini }
        let travel = {
            // The pull still moves everything the view draws, its mask too.
            mask.frame = self.presenting ? bounds : geometry.bar.offsetBy(dx: 0, dy: -self.pulled)
            mask.layer.cornerRadius = self.presenting ? filledRadius : barRadius
            if let flyer, let artworkTarget {
                flyer.frame = view.convert(artworkTarget, to: context.containerView)
                flyer.layer.cornerRadius = DulcetMetrics.artworkCornerRadius(forSize: artworkTarget.width)
            }
        }
        let fade = Self.crossfadeShare * duration
        UIView.animate(withDuration: fade, delay: presenting ? 0 : duration - fade,
                       options: [.curveLinear, .allowUserInteraction]) {
            view.alpha = self.presenting ? 1 : 0
        }
        let completion: (Bool) -> Void = { [weak self] _ in
            guard let self else { return }
            let finished = !context.transitionWasCancelled
            view.mask = nil
            view.alpha = 1
            view.layer.sublayerTransform = CATransform3DIdentity
            let shown = self.presenting == finished
            if !shown { view.removeFromSuperview() }
            context.completeTransition(finished)
            if shown {
                view.transform = .identity
                view.frame = context.containerView.bounds
                view.setNeedsLayout()
                // Landed: the player's own content arrives under the copy, then the copy goes.
                self.morph?.setContentHidden(false, fade: Self.contentArrival)
                if let flyer {
                    UIView.animate(withDuration: 0.16, delay: 0.18, options: [.curveEaseOut]) {
                        flyer.alpha = 0
                    } completion: { _ in flyer.removeFromSuperview() }
                }
            } else {
                flyer?.removeFromSuperview()
                self.morph?.setContentHidden(false, fade: nil)
            }
        }
        if interactive {
            UIView.animate(withDuration: duration, delay: 0, options: [.curveLinear, .allowUserInteraction],
                           animations: travel, completion: completion)
        } else {
            UIView.animate(withDuration: duration, delay: 0, usingSpringWithDamping: 1,
                           initialSpringVelocity: max(0, pullVelocity) / max(1, geometry.bar.minY - pulled),
                           options: [.allowUserInteraction], animations: travel, completion: completion)
        }
    }

    /// Without a mini player on screen to grow from, the player slides; Reduce Motion cross-fades.
    private func slide(_ view: UIView, context: any UIViewControllerContextTransitioning) {
        view.layer.cornerCurve = .continuous
        view.layer.masksToBounds = true
        view.layer.cornerRadius = presenting && !reduceMotion ? 24 : 0
        // Reduce Motion removes the spatial animation, while keeping the gesture's completion
        // rules. UIKit's native modal accessibility and focus restoration still apply.
        let offscreen = CGAffineTransform(translationX: 0, y: travel)
        if presenting {
            view.transform = reduceMotion ? .identity : offscreen
            view.alpha = reduceMotion ? 0 : 1
        }
        let animations = {
            view.transform = self.reduceMotion ? .identity : (self.presenting ? .identity : offscreen)
            view.alpha = self.reduceMotion && !self.presenting ? 0 : 1
            view.layer.cornerRadius = self.presenting || self.reduceMotion ? 0 : 24
        }
        let completion: (Bool) -> Void = { [weak self] _ in
            guard let self else { return }
            let finished = !context.transitionWasCancelled
            view.mask = nil
            view.transform = .identity
            view.layer.cornerRadius = 0
            view.layer.sublayerTransform = CATransform3DIdentity
            view.alpha = 1
            if (self.presenting && !finished) || (!self.presenting && finished) { view.removeFromSuperview() }
            context.completeTransition(finished)
            if self.presenting == finished {
                // A canceled dismissal restores UIKit's saved geometry after completion.
                // Establish the visible resting frame then, rather than changing that saved
                // frame while the percent-driven transition is rewinding.
                view.transform = .identity
                view.frame = context.containerView.bounds
                view.setNeedsLayout()
            }
        }
        if interactive {
            UIView.animate(withDuration: transitionDuration(using: context), delay: 0,
                           options: [.curveLinear, .allowUserInteraction], animations: animations, completion: completion)
        } else {
            UIView.animate(withDuration: transitionDuration(using: context), delay: 0,
                           usingSpringWithDamping: 1, initialSpringVelocity: 0,
                           options: [.allowUserInteraction], animations: animations, completion: completion)
        }
    }

    func updateRubber(distance: CGFloat, travel: CGFloat) {
        let excess = distance < 0 ? distance : max(0, distance - travel)
        let rubber = excess / (1 + abs(excess) / 80)
        if !reduceMotion {
            movingView?.layer.sublayerTransform = CATransform3DMakeTranslation(0, -rubber, 0)
        }
    }

    func returnRubber() {
        guard let view = movingView,
              !CATransform3DEqualToTransform(view.layer.sublayerTransform, CATransform3DIdentity) else { return }
        UIView.animate(withDuration: 0.2, delay: 0, options: [.beginFromCurrentState, .curveEaseOut]) {
            view.layer.sublayerTransform = CATransform3DIdentity
        }
    }

}
private struct DulcetPlayerTransitionKey: EnvironmentKey {
    static let defaultValue: DulcetPlayerTransition? = nil
}

extension EnvironmentValues {
    var dulcetPlayerTransition: DulcetPlayerTransition? {
        get { self[DulcetPlayerTransitionKey.self] }
        set { self[DulcetPlayerTransitionKey.self] = newValue }
    }
}

/// A noninteractive geometry marker: the pan recognizer lives on the window/presented view,
/// and consults these current UIKit bounds at touch-down, without a SwiftUI state update per frame.
/// The morph reads the artwork and capsule markers the same way when a transition starts.
@MainActor
final class DulcetPlayerGestureRegion: UIView {
    enum Role {
        /// The mini player's open control: an upward pan there opens the player.
        case source
        /// A control on the player whose drags are its own (the scrubber, lyrics, Up Next).
        case protected
        /// The mini player's capsule, which the player grows from and shrinks into.
        case miniBar
        /// The mini player's cover.
        case miniArtwork
        /// A cover on the player: the stacked cover, or the lyrics and Up Next header's.
        case playerArtwork
    }
    var transition: DulcetPlayerTransition?
    var role: Role = .protected
    var isVisible: Bool {
        guard bounds.width > 0, bounds.height > 0 else { return false }
        var ancestor: UIView? = self
        while let view = ancestor {
            if view.isHidden || view.alpha < 0.01 { return false }
            ancestor = view.superview
        }
        return window != nil
    }
    /// Laid out in a window, whether or not the morph has faded its content for the moment.
    var isPlaced: Bool {
        guard bounds.width > 0, bounds.height > 0, window != nil else { return false }
        var ancestor: UIView? = self
        while let view = ancestor {
            if view.isHidden { return false }
            ancestor = view.superview
        }
        return true
    }
    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil { transition?.register(self) }
    }
}

private struct DulcetPlayerRegion: UIViewRepresentable {
    let transition: DulcetPlayerTransition?
    let role: DulcetPlayerGestureRegion.Role
    func makeUIView(context: Context) -> DulcetPlayerGestureRegion {
        let view = DulcetPlayerGestureRegion()
        view.isUserInteractionEnabled = false
        view.role = role
        view.transition = transition
        return view
    }
    func updateUIView(_ view: DulcetPlayerGestureRegion, context: Context) {
        view.role = role
        view.transition = transition
        transition?.register(view)
    }
}

extension View {
    func dulcetPlayerGestureRegion(source: Bool = false) -> some View {
        modifier(DulcetPlayerRegionModifier(role: source ? .source : .protected))
    }

    /// Marks a frame the player's grow-and-shrink morph travels from or to.
    func dulcetPlayerMorphAnchor(_ role: DulcetPlayerGestureRegion.Role) -> some View {
        modifier(DulcetPlayerRegionModifier(role: role))
    }
}

private struct DulcetPlayerRegionModifier: ViewModifier {
    @Environment(\.dulcetPlayerTransition) private var transition
    let role: DulcetPlayerGestureRegion.Role
    func body(content: Content) -> some View {
        content
            // The flyer is drawn exactly over the player's cover while content is hidden, so the
            // cover goes at once instead of fading behind a flyer that has already moved.
            .animation(nil) {
                $0.opacity(role == .playerArtwork && transition?.morph.contentHidden == true ? 0 : 1)
            }
            .background(DulcetPlayerRegion(transition: transition, role: role))
    }
}
struct DulcetPlayerPresenter: UIViewControllerRepresentable {
    let transition: DulcetPlayerTransition
    let content: () -> AnyView
    var artworkImage: () -> CGImage? = { nil }
    func makeCoordinator() -> DulcetPlayerTransition { transition }
    static func dismantleUIViewController(_ controller: UIViewController, coordinator: DulcetPlayerTransition) {
        coordinator.invalidate()
    }
    func makeUIViewController(context: Context) -> UIViewController {
        let controller = Anchor()
        controller.transition = transition
        controller.view.isUserInteractionEnabled = false
        transition.presenter = controller
        return controller
    }
    private final class Anchor: UIViewController {
        weak var transition: DulcetPlayerTransition?

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            transition?.presenterDidAppear()
        }
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {
        transition.presenter = controller
        transition.updateContent(content)
        transition.artworkImage = artworkImage
    }
}
#endif
