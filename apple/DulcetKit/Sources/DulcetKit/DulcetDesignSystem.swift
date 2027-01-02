#if os(macOS) || os(iOS) || os(tvOS)
#if os(macOS)
import AppKit
#elseif os(iOS) || os(tvOS)
import UIKit
#endif
import SwiftUI

enum DulcetSpacing {
#if os(tvOS)
    static let xxs: CGFloat = 8
    static let xs: CGFloat = 12
    static let sm: CGFloat = 18
    static let md: CGFloat = 24
    static let lg: CGFloat = 36
    static let xl: CGFloat = 52
    static let xxl: CGFloat = 72
#else
    static let xxs: CGFloat = 4
    static let xs: CGFloat = 8
    static let sm: CGFloat = 12
    static let md: CGFloat = 16
    static let lg: CGFloat = 24
    static let xl: CGFloat = 32
    static let xxl: CGFloat = 44
#endif
}

enum DulcetMetrics {
    /// Signing in with another device: a page's column, the Mac's sheet, and the boxes of a six-digit code.
#if os(tvOS)
    static let joinPageWidth: CGFloat = 1000
    static let joinSquareSize: CGFloat = 340
    /// Read from the sofa, so larger than the one a new television shows beside its form.
    static let servicesSquareSize: CGFloat = 480
    static let joinDigitsSize: CGFloat = 88
#else
    static let joinPageWidth: CGFloat = 420
    static let joinSquareSize: CGFloat = 176
    static let joinDigitsSize: CGFloat = 44
#endif
    static let joinLargeDigitsSize: CGFloat = 56
    static let joinPanelWidth: CGFloat = 560
    static let macSignInWidth: CGFloat = 480
    static let macSignInIconSize: CGFloat = 80
    static let joinSheetSize = CGSize(width: 460, height: 520)
    static let joinSquareCornerRadius: CGFloat = 16
    static let joinSymbolSize: CGFloat = 48
    static let joinButtonMinHeight: CGFloat = 32
    static let joinBoxSize = CGSize(width: 48, height: 60)
    static let joinBoxDigitSize: CGFloat = 30
    static let joinBoxCornerRadius: CGFloat = 10
    /// AutoPlay and DJ mode, in Up Next's header.
    static let queueSwitchSize: CGFloat = 36
    /// One of the two discs between songs that are mixed.
    static let queueJointSize: CGFloat = 7
    /// A form on a television, in the middle of the screen.
    static let tvFormWidth: CGFloat = 1200
    static let sidebarMinWidth: CGFloat = 210
    /// Keeps a list from touching the sidebar, so that it ends there and does not run on beneath it.
    static let listSidebarGap: CGFloat = 1
    /// The Mac's list of artists beside an artist's page.
    static let macArtistListWidth: CGFloat = 256
    static let macArtistRowArtworkSize: CGFloat = 36
    static let macArtistListLargeTextWidth: CGFloat = 340
    /// What a Mac list in the inset style adds above and below a row's content, together.
    static let macInsetListRowMargins: CGFloat = 8
    /// How much of a scrolling page's height a message in place of its content takes: the page's title
    /// stands above it, and the player's bar floats over the end.
    static let stateMessageShare: CGFloat = 0.8
    /// The height of a page whose list cannot tell its message.
    static let stateMessagePageHeight: CGFloat = 600
    static let macArtistListMinWidth: CGFloat = 180
    /// Artists on iPad: the column of names, and the narrowest page that has room for an artist beside it.
    static let padArtistListWidth: CGFloat = 320
    static let padArtistColumnsMinWidth: CGFloat = 700
    /// The artist's round picture beside the names.
    static let padArtistBesideArtworkSize: CGFloat = 160
    /// The width a page's covers are kept near. Music's: four across in a window 1,180 points wide, five
    /// at 1,518, and three in the smallest.
    static let macCoverWidth: CGFloat = 220
    static let macLargeTextCoverWidth: CGFloat = 260
    static let macCoverSpacing: CGFloat = 20
    static let artworkCornerRadius: CGFloat = 12
    static let denseRowArtworkSize: CGFloat = 28
    static let denseRowSeparatorInset: CGFloat = 36
    static let denseRowVerticalPadding: CGFloat = 2
    /// The cover of a song that cannot play now, beside a title in the secondary text colour.
    static let unavailableArtworkOpacity: CGFloat = 0.45
    static let captureWidth: CGFloat = 1180
    static let captureHeight: CGFloat = 732
}

// MARK: - Layout tokens
//
// The one source for sizes, widths and margins a view would otherwise write as a literal. A view
// that needs a value not here adds a token in this extension with a line naming its use; it never
// writes the number in place. `docs/DESIGN-CONVENTIONS.md` describes where each one applies.
extension DulcetMetrics {
    /// The disc of a one-tap control on a cover or at the end of a row; its hit area is `minimumTouchTarget`.
    static let coverButtonSize: CGFloat = 30
    /// The hint to connect a streaming service: covers laid over one another, on the player's cover and above the small player.
    static let serviceHintCoverSize: CGFloat = 48
    static let serviceHintCoverOverlap: CGFloat = 15
    static let serviceHintSmallCoverSize: CGFloat = 42
    static let serviceHintSmallCoverOverlap: CGFloat = 17
    static let serviceHintCoverRing: CGFloat = 2
    static let serviceHintCornerRadius: CGFloat = 22
    static let serviceHintWordsWidth: CGFloat = 108
    /// On a cover smaller than the first, the hint stands past its edges, as wide as the second.
    static let serviceHintSmallestCover: CGFloat = 240
    static let serviceHintWidthPastCover: CGFloat = 300
    static let serviceHintMaxWidth: CGFloat = 460

    /// Corner radius for square artwork drawn `size` points wide. One fixed 12 pt radius turned a
    /// 28 pt thumbnail into a circle, the shape Dulcet keeps for artists. Artists stay `Circle()`.
    static func artworkCornerRadius(forSize size: CGFloat) -> CGFloat {
        switch size {
        case ...32: 5
        case ...64: 6
        case ...120: 8
        default: artworkCornerRadius
        }
    }

    /// A song or list row's artwork. iPhone and iPad scale it with text (`@ScaledMetric`) up to
    /// `rowArtworkMaxSize`.
#if os(tvOS)
    static let rowArtworkSize: CGFloat = 72
#elseif os(macOS)
    static let rowArtworkSize: CGFloat = 32
#else
    static let rowArtworkSize: CGFloat = 48
#endif
    static let rowArtworkMaxSize: CGFloat = 88
    /// A playlist's cover in a list of playlists on iPhone and iPad.
    static let playlistRowArtworkSize: CGFloat = 64
    /// A folder of playlists: the room around and between the covers in its picture, and its symbol while it is empty, as shares of its side.
    static let folderGapShare: CGFloat = 0.08
    static let folderSymbolShare: CGFloat = 0.4
    /// The line around a folder that takes what is dragged over it.
    static let dropOutlineWidth: CGFloat = 2
    /// The sign on a playlist that is only an idea yet, as a share of its cover, up to `coverButtonSize`.
    static let ideaSignShare: CGFloat = 0.36
    /// The dots around a playlist while it is being made, and the distance from one to the next.
#if os(tvOS)
    static let outlineDotSize: CGFloat = 5
    static let outlineDotSpacing: CGFloat = 14
#else
    static let outlineDotSize: CGFloat = 3
    static let outlineDotSpacing: CGFloat = 8
#endif
    /// The circle at the top of the page of an artist without a photo.
    static let artistPlainArtworkSize: CGFloat = 140
    /// Play and Shuffle over a list keep to the width of a phone on iPad.
    static let listActionsMaxWidth: CGFloat = 440
    /// Between the mark and the word of a collection's Play or Pause on iPhone and iPad. Grows with text.
    static let playLabelGap: CGFloat = 6
    /// A row's artwork when it stacks above the text at accessibility sizes.
    static let stackedRowArtworkSize: CGFloat = 64

    /// A row's minimum height, with or without artwork.
    static func rowMinHeight(artwork: Bool) -> CGFloat {
#if os(tvOS)
        artwork ? 88 : 66
#elseif os(macOS)
        artwork ? 44 : 28
#else
        artwork ? 56 : 44
#endif
    }

    /// Always reserved before a row's duration, empty when the row has no status glyph, so every
    /// duration in a list ends on one edge.
#if os(tvOS)
    static let trailingStatusSlotWidth: CGFloat = 24
#else
    static let trailingStatusSlotWidth: CGFloat = 16
#endif

    /// A song row's number column, before Dynamic Type scaling: two digits of the callout font.
    static let songRowIndexColumnWidth: CGFloat = 22
    /// A song row's download glyph, before Dynamic Type scaling, and the most it grows to.
    static let songRowStatusGlyphSize: CGFloat = 12
    static let songRowStatusGlyphMaxSize: CGFloat = 22
    /// Who put a song into a shared playlist, at the end of its row, and the initial's share of any person's disc.
    static let songRowPersonSize: CGFloat = 24
    static let personInitialShare: CGFloat = 0.46
    /// A person on the page of who is in a playlist, and in the line that opens it: there the discs lie over
    /// each other, with a ring of the page around each.
    static let personRowSize: CGFloat = 40
    static let personLineSize: CGFloat = 24
    static let personLineOverlap: CGFloat = 6
    static let personLineRing: CGFloat = 2
    /// How much of the screen the page of people takes on a phone before its own height is known.
    static let peopleSheetShare: CGFloat = 0.7
    /// A context menu's lifted preview: a cover's square, and an artist's circle.
    static let contextMenuCoverPreviewSize: CGFloat = 260
    static let contextMenuArtistPreviewSize: CGFloat = 200
    static let contextMenuSongCoverSize: CGFloat = 84
    static let contextMenuSongCardWidth: CGFloat = 320
    /// A place at the foot of New and Radio on the Mac: its least width, several across, and its height.
    static let macPlaceMinimumWidth: CGFloat = 180
    static let macPlaceHeight: CGFloat = 48
    /// A Mac song row's More button: a borderless glyph shown on hover and selection.
    static let macRowMoreButtonSize: CGFloat = 24
    /// The fill behind the selected song in a Mac list.
    static let macRowSelectionCornerRadius: CGFloat = 6
    /// The Mac sidebar's rows and headings, as tall as Music's, before Dynamic Type scaling.
    static let macSidebarRowHeight: CGFloat = 32
    static let macSidebarHeadingHeight: CGFloat = 24
    /// What AppKit leaves free above a heading in a sidebar.
    static let macSidebarHeadingGap: CGFloat = 13
    /// The Mac sidebar's symbol column, and a playlist's cover in it.
    static let macSidebarIconColumnWidth: CGFloat = 24
    static let macSidebarArtworkSize: CGFloat = 20
    /// An artist's albums in My Library on the Mac: the cover above the songs, or, with this much room, beside them.
    static let macLibraryArtistCover: CGFloat = 100
    static let macLibraryArtistWideCover: CGFloat = 160
    static let macLibraryArtistWideWidth: CGFloat = 600
    /// The arrow that folds a list in the Mac sidebar, and the + beside it.
    static let macSidebarControlWidth: CGFloat = 22
    /// The Mac's player bar, as wide and tall as Music's. Its song area keeps room for a few words.
    static let macPlayerBarMaxWidth: CGFloat = 700
    static let macPlayerBarButtonSize: CGFloat = 32
    /// The Settings window's Server pane: room for "Sign In" or a failed connection with its button.
    static let macServerPaneMinHeight: CGFloat = 200
    static let macPlayerBarArtworkSize: CGFloat = 36
    /// The least room for the song's words before the bar leaves something out, and once nothing is left to leave out.
    static let macPlayerBarWordsWidth: CGFloat = 110
    static let macPlayerBarWordsMinWidth: CGFloat = 60
    static let macPlayerBarHairlineHeight: CGFloat = 2
    static let macPlayerBarScrubberHeight: CGFloat = 5
    static let macPlayerBarTimesHeight: CGFloat = 14
    /// A mode that is off, or a control with nothing to act on, in the Mac's player bar.
    static let macPlayerBarOffOpacity: Double = 0.4
    static let macVolumeSliderWidth: CGFloat = 200
    /// The Mac's Songs table: rows and type as dense as Music's, before Dynamic Type scaling.
    static let macSongTableRowHeight: CGFloat = 22
    static let macSongTableFontSize: CGFloat = 12
    static let macFavoriteTileWidth: CGFloat = 150
    static let macPageHeadingSize: CGFloat = 34
    static let macPageHeadingLineHeight: CGFloat = 41
    /// How far a page's heading reaches up into the page's margin, to stand as close under the toolbar as Music's.
    static let macPageHeadingRise: CGFloat = 24
    /// A playlist's songs on the Mac, in columns once the page is wide enough: what Artist and Album take of
    /// it. The system's list keeps `macListRowMargin` free on both sides of a row by itself.
    static let macListColumnsMinWidth: CGFloat = 620
    static let macListArtistShare: CGFloat = 0.22
    static let macListAlbumShare: CGFloat = 0.28
    static let macListRowMargin: CGFloat = 8
    /// Lyrics or Up Next beside a page on the Mac.
    static let macSidePanelMinWidth: CGFloat = 220
    static let macMiniPlayerWidth: CGFloat = 300
    static let macMiniPlayerCoverSize: CGFloat = 48
    static let macMiniPlayerPanelHeight: CGFloat = 320
    static let macMiniPlayerWindowButtonSize: CGFloat = 26
    static let macSidePanelMaxWidth: CGFloat = 360
    static let macSidePanelShare: CGFloat = 0.21
    /// The sheet that picks songs for a playlist on the Mac: room for about eight songs.
    static let macPickerSheetSize = CGSize(width: 480, height: 520)
    /// The Mac's page of people is as high as what is on it, up to this.
    static let macPeopleSheetMaxHeight: CGFloat = 640
    /// Get Info on the Mac.
    static let macSongInfoWidth: CGFloat = 420
    static let macSongInfoCover: CGFloat = 88
    /// The rules of a smart playlist on the Mac: one rule to a line.
    static let macRulesSheetSize = CGSize(width: 600, height: 560)
    /// In a rule, a number of up to six digits, before Dynamic Type scaling, and what is typed into on iPhone and iPad.
    static let smartNumberWidth: CGFloat = 76
    static let smartFieldHeight: CGFloat = 36

    /// The artist hero's Play glyph frame inside its glass circle, and Shuffle's beside it.
    static let heroPlayGlyphFrame: CGFloat = 40
    static let heroSecondaryGlyphFrame: CGFloat = 30
    /// The symbols in the round buttons over a list of albums with their songs, on iPad.
    static let albumsHeaderGlyphFrame: CGFloat = 22
    /// The artwork on Search's Top Result card, about twice a row's, so the best match leads the page.
    static let topResultArtworkSize: CGFloat = 96
    /// The smallest tappable area on iPhone and iPad (HIG).
    static let minimumTouchTarget: CGFloat = 44
    /// An Up Next row lifted by its reorder handle: the card it floats on while it moves.
    static let liftedRowCornerRadius: CGFloat = 12
    /// The app's own icon at the head of the support page, and its corner on iPhone and iPad.
    static let appIconSize: CGFloat = 64
    static let appIconCornerRadius: CGFloat = 14
    /// A list's leading icon column (settings rows, menus), before Dynamic Type scaling.
    static let listIconColumnWidth: CGFloat = 28
    /// A shelf tile on iPhone. Regular widths use an adaptive grid of `gridTileMinimumWidth`.
    static let shelfTileWidth: CGFloat = 160
    /// The narrowest tile in a Mac or iPad adaptive grid.
    static let gridTileMinimumWidth: CGFloat = 120
    /// The widest a state message's body runs (`DulcetStateMessage`), about 60 characters at the
    /// platform's body size, so it wraps in two or three balanced lines rather than one long one.
#if os(tvOS)
    static let stateMessageMaxWidth: CGFloat = 880
#else
    static let stateMessageMaxWidth: CGFloat = 420
#endif
    /// The widest a Mac Settings form runs.
    static let macFormMaxWidth: CGFloat = 520
    /// Nothing beyond the tvOS safe area: the 80 pt overscan inset is the page margin.
    static let tvPageInset: CGFloat = 0
    /// The column of pages in Apple TV's Library. Four covers stand beside it.
    static let tvLibraryColumnWidth: CGFloat = 420
    /// The symbols of that column, so the words beside them share an edge.
    static let tvLibrarySymbolWidth: CGFloat = 44
    /// The playing song's bar on Apple TV: at rest, with the remote on it, and the mark that then rides on it.
    static let tvScrubberHeight: CGFloat = 10
    static let tvScrubberFocusedHeight: CGFloat = 16
    static let tvScrubberKnobSize: CGFloat = 36
    /// The line with a page's name beside that column, as tall as the controls on it.
    static let tvPageHeadingHeight: CGFloat = 72
    /// Where the system's minimum layout margin steps from 16 to 20 pt: Plus and Max iPhones and
    /// every regular-width iPad column.
    static let wideLayoutMarginThreshold: CGFloat = 414

    /// A detail header's artwork beside its text at regular width (`DulcetDetailHeader`).
    static let detailHeaderArtworkSize: CGFloat = 220
    /// The same on a Mac page at least `macWideDetailWidth` wide, as large as Music's.
    static let macWideDetailArtworkSize: CGFloat = 270
    static let macWideDetailWidth: CGFloat = 760
    static let macSmallestWindow = CGSize(width: 900, height: 600)
    /// An artist without a photo gets a band of colour across the Mac's page, and no less than that with one.
    static let macArtistBandHeight: CGFloat = 240
    /// How much of what a wide page cuts from an artist's photo comes off its top.
    static let macArtistPhotoCutFromTop: CGFloat = 0.25
    /// Play and Shuffle on a Mac detail page keep one width whatever they say.
    static let macDetailActionMinWidth: CGFloat = 88
    /// The largest a stacked detail header's artwork grows, above its centred text.
    static let detailHeaderStackedArtworkMaxSize: CGFloat = 260
    /// The stacked artwork's cap at accessibility text sizes, so Play stays on a phone's first screen.
    static let detailHeaderAccessibilityArtworkMaxSize: CGFloat = 180
    /// The smallest a stacked detail header's artwork shrinks, on the narrowest column.
    static let detailHeaderStackedArtworkMinSize: CGFloat = 120
    /// The room a stacked detail header's artwork leaves on each side of the page.
    static let detailHeaderStackedArtworkSideRoom: CGFloat = 32
    /// The widest a detail header's Play and Shuffle pair runs.
    static let detailHeaderActionsMaxWidth: CGFloat = 400
    /// The widest Play runs between the two circles on an album's or a playlist's page.
    static let detailHeaderPlayMaxWidth: CGFloat = 176

    /// The one horizontal content margin, for a page `width` points wide. Every tab root, detail
    /// page, shelf, song row and destination status starts here, so the content sits on the
    /// navigation bar's large-title edge. Apply it with
    /// `.contentMargins(.horizontal, margin, for: .scrollContent)` so scroll indicators and edge
    /// effects stay at the window edge.
    ///
    /// iPhone and iPad follow the system's minimum layout margin, the edge the large title and an
    /// inset `List` use: 16 pt on standard phones and 20 pt on Max phones and iPad
    /// (`DulcetKitIOSTests` checks it against `systemMinimumLayoutMargins` on the host device).
    /// The Mac uses 24 pt at every width; Apple TV adds nothing to its safe area.
    static func contentMargin(forWidth width: CGFloat) -> CGFloat {
#if os(tvOS)
        tvPageInset
#elseif os(macOS)
        DulcetSpacing.lg
#else
        width < wideLayoutMarginThreshold ? DulcetSpacing.md : 20
#endif
    }
}

extension Color {
#if os(macOS)
    static let dulcetAccent = Color(nsColor: DulcetContrastColor.accent)
    static let dulcetSecondaryText = Color(nsColor: DulcetContrastColor.secondaryText)
    static let dulcetOffline = Color(nsColor: DulcetContrastColor.offline)
    static let dulcetDanger = Color(nsColor: DulcetContrastColor.danger)
    static let dulcetOnline = Color(nsColor: DulcetContrastColor.online)
    static let dulcetRequest = Color(nsColor: DulcetContrastColor.request)
    static let dulcetRequested = Color(nsColor: DulcetContrastColor.requested)
    static let dulcetRequestedFill = Color(nsColor: DulcetContrastColor.requestedFill)
    static let dulcetWindow = Color(nsColor: .windowBackgroundColor)
    static let dulcetControl = Color(nsColor: .controlBackgroundColor)
    /// The system's grey for a selection while the keyboard is elsewhere.
    static let dulcetUnfocusedSelection = Color(nsColor: .unemphasizedSelectedContentBackgroundColor)
    /// What a best match or a recent search stands on: a quiet fill, as a selection's grey was too heavy there.
    static let dulcetPlate = Color(nsColor: .tertiarySystemFill)
    /// The sidebar's lit row as AppKit draws it, sampled on macOS 27.3. Only its text's contrast is
    /// measured against this; nothing is filled with it.
    static let dulcetSidebarSelection = Color(nsColor: DulcetContrastColor.sidebarSelection)
    static let dulcetSeparator = Color(nsColor: .separatorColor)
#elseif os(iOS)
    static let dulcetAccent = Color(uiColor: DulcetContrastColor.accent)
    /// Behind the one chosen among several chips: quieter than a button's fill, so the covers stay the loudest.
    static let dulcetAccentTint = Color(uiColor: DulcetContrastColor.accent).opacity(0.14)
    static let dulcetSecondaryText = Color(uiColor: DulcetContrastColor.secondaryText)
    static let dulcetOffline = Color(uiColor: DulcetContrastColor.offline)
    static let dulcetDanger = Color(uiColor: DulcetContrastColor.danger)
    static let dulcetOnline = Color(uiColor: DulcetContrastColor.online)
    static let dulcetRequest = Color(uiColor: DulcetContrastColor.request)
    static let dulcetRequested = Color(uiColor: DulcetContrastColor.requested)
    static let dulcetRequestedFill = Color(uiColor: DulcetContrastColor.requestedFill)
    static let dulcetWindow = Color(uiColor: .systemBackground)
    static let dulcetControl = Color(uiColor: .secondarySystemBackground)
    static let dulcetSeparator = Color(uiColor: .separator)
#elseif os(tvOS)
    static let dulcetRequest = Color(uiColor: DulcetContrastColor.request)
    static let dulcetRequested = Color(uiColor: DulcetContrastColor.requested)
    static let dulcetRequestedFill = Color(uiColor: DulcetContrastColor.requestedFill)
    static let dulcetAccent = Color(uiColor: DulcetContrastColor.accent)
    static let dulcetSecondaryText = Color(uiColor: DulcetContrastColor.secondaryText)
    static let dulcetOffline = Color(uiColor: DulcetContrastColor.offline)
    static let dulcetDanger = Color(uiColor: DulcetContrastColor.danger)
    static let dulcetOnline = Color(uiColor: DulcetContrastColor.online)
    static let dulcetWindow = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .light
            ? UIColor(red: 0.93, green: 0.94, blue: 0.96, alpha: 1)
            : UIColor(red: 0.035, green: 0.043, blue: 0.065, alpha: 1)
    })
    static let dulcetControl = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .light
            ? UIColor(red: 0.84, green: 0.86, blue: 0.90, alpha: 1)
            : UIColor(red: 0.11, green: 0.13, blue: 0.18, alpha: 1)
    })
    static let dulcetSeparator = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .light
            ? UIColor.black.withAlphaComponent(0.22)
            : UIColor.white.withAlphaComponent(0.24)
    })
#endif
}

enum DulcetContrastColor {
#if os(macOS)
    static let accent = adaptive(
        name: "DulcetAccent",
        light: NSColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 1),
        dark: NSColor(red: 0.47, green: 0.64, blue: 1.00, alpha: 1)
    )
    static let secondaryText = adaptive(
        name: "DulcetSecondaryText",
        light: NSColor(red: 0.36, green: 0.36, blue: 0.38, alpha: 1),
        dark: NSColor(red: 0.74, green: 0.74, blue: 0.77, alpha: 1)
    )
    static let offline = adaptive(
        name: "DulcetOffline",
        light: NSColor(red: 0.52, green: 0.27, blue: 0.02, alpha: 1),
        dark: NSColor(red: 1.00, green: 0.68, blue: 0.28, alpha: 1)
    )
    static let danger = adaptive(
        name: "DulcetDanger",
        light: NSColor(red: 0.68, green: 0.10, blue: 0.14, alpha: 1),
        dark: NSColor(red: 1.00, green: 0.46, blue: 0.49, alpha: 1)
    )
    /// A connected server's status: green, distinct from the accent that marks a selection.
    static let online = adaptive(
        name: "DulcetOnline",
        light: NSColor(red: 0.10, green: 0.50, blue: 0.22, alpha: 1),
        dark: NSColor(red: 0.30, green: 0.84, blue: 0.42, alpha: 1)
    )

    static let sidebarSelection = adaptive(
        name: "DulcetSidebarSelection",
        light: NSColor(red: 0.90, green: 0.91, blue: 0.91, alpha: 1),
        dark: NSColor(red: 0.18, green: 0.18, blue: 0.19, alpha: 1)
    )

    /// The Request button keeps one blue in light and dark; once asked, its mark stands on a soft fill.
    static let request = NSColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 1)
    static let requested = adaptive(
        name: "DulcetRequested",
        light: NSColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 1),
        dark: NSColor(red: 1, green: 1, blue: 1, alpha: 1)
    )
    static let requestedFill = adaptive(
        name: "DulcetRequestedFill",
        light: NSColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 0.15),
        dark: NSColor(red: 1, green: 1, blue: 1, alpha: 0.20)
    )

    private static func adaptive(name: String, light: NSColor, dark: NSColor) -> NSColor {
        NSColor(name: NSColor.Name(name)) { appearance in
            appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? dark : light
        }
    }

    /// One of the colors of a person's disc (`DulcetPersonHue`), as 0xRRGGBB.
    static func person(_ name: String, light: UInt32, dark: UInt32) -> Color {
        func color(_ rgb: UInt32) -> NSColor {
            NSColor(red: CGFloat(rgb >> 16 & 255) / 255, green: CGFloat(rgb >> 8 & 255) / 255, blue: CGFloat(rgb & 255) / 255, alpha: 1)
        }
        return Color(nsColor: adaptive(name: "DulcetPerson" + name, light: color(light), dark: color(dark)))
    }
#elseif os(iOS) || os(tvOS)
    static let accent = adaptive(
        light: UIColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 1),
        dark: UIColor(red: 0.47, green: 0.64, blue: 1.00, alpha: 1)
    )
    static let secondaryText = adaptive(
        light: UIColor(red: 0.36, green: 0.36, blue: 0.38, alpha: 1),
        dark: UIColor(red: 0.74, green: 0.74, blue: 0.77, alpha: 1)
    )
    static let offline = adaptive(
        light: UIColor(red: 0.52, green: 0.27, blue: 0.02, alpha: 1),
        dark: UIColor(red: 1.00, green: 0.68, blue: 0.28, alpha: 1)
    )
    static let danger = adaptive(
        light: UIColor(red: 0.68, green: 0.10, blue: 0.14, alpha: 1),
        dark: UIColor(red: 1.00, green: 0.46, blue: 0.49, alpha: 1)
    )
    /// A connected server's status: green, distinct from the accent that marks a selection.
    static let online = adaptive(
        light: UIColor(red: 0.10, green: 0.50, blue: 0.22, alpha: 1),
        dark: UIColor(red: 0.30, green: 0.84, blue: 0.42, alpha: 1)
    )

    /// The Request button keeps one blue in light and dark; once asked, its mark stands on a soft fill.
    static let request = UIColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 1)
    static let requested = adaptive(
        light: UIColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 1),
        dark: UIColor(red: 1, green: 1, blue: 1, alpha: 1)
    )
    static let requestedFill = adaptive(
        light: UIColor(red: 0.20, green: 0.34, blue: 0.78, alpha: 0.15),
        dark: UIColor(red: 1, green: 1, blue: 1, alpha: 0.20)
    )

    private static func adaptive(light: UIColor, dark: UIColor) -> UIColor {
        UIColor { traits in
            traits.userInterfaceStyle == .dark ? dark : light
        }
    }

    /// One of the colors of a person's disc (`DulcetPersonHue`), as 0xRRGGBB.
    static func person(_ name: String, light: UInt32, dark: UInt32) -> Color {
        func color(_ rgb: UInt32) -> UIColor {
            UIColor(red: CGFloat(rgb >> 16 & 255) / 255, green: CGFloat(rgb >> 8 & 255) / 255, blue: CGFloat(rgb & 255) / 255, alpha: 1)
        }
        return Color(uiColor: adaptive(light: color(light), dark: color(dark)))
    }
#endif
}

/// Explicit authored color pairs. Native-control and state-driven pairs are outside this registry.
enum DulcetRegisteredContrastPair: String, CaseIterable, Hashable, Sendable {
    case primaryTextOnWindow = "primary-text/window"
    case secondaryTextOnWindow = "secondary-text/window"
    case primaryTextOnControl = "primary-text/control"
    case secondaryTextOnControl = "secondary-text/control"
    case primaryTextOnThinMaterial = "primary-text/thin-material"
    case secondaryTextOnThinMaterial = "secondary-text/thin-material"
    case primaryTextOnRegularMaterial = "primary-text/regular-material"
    case secondaryTextOnRegularMaterial = "secondary-text/regular-material"
    case accentIconOnWindow = "accent-icon/window"
    /// Text links: an artist or album name that navigates.
    case accentTextOnWindow = "accent-text/window"
    /// A prominent button's label on the accent fill. The label takes the window colour, so it
    /// is light on the dark accent of light mode and dark on the light accent of dark mode --
    /// the ancestor's primary-text style would otherwise paint it black on blue.
    case labelOnAccentFill = "label/accent-fill"
#if os(iOS)
    /// The order a list is in, among the others it offers.
    case accentTextOnAccentTint = "accent-text/accent-tint"
#endif
    /// The Request button's mark, before and after the tap.
    case requestIconOnFill = "request-icon/request-fill"
    case requestedIconOnFill = "requested-icon/requested-fill"
#if os(macOS)
    /// The selected song's row while the keyboard is elsewhere.
    case primaryTextOnUnfocusedSelection = "primary-text/unfocused-selection"
    case secondaryTextOnUnfocusedSelection = "secondary-text/unfocused-selection"
    /// Search's best matches and recent searches.
    case primaryTextOnPlate = "primary-text/plate"
    case secondaryTextOnPlate = "secondary-text/plate"
    /// The lit row of the sidebar.
    case accentTextOnSidebarSelection = "accent-text/sidebar-selection"
#endif
    case primaryTextOnOfflineTint = "primary-text/offline-tint"
    case secondaryTextOnOfflineTint = "secondary-text/offline-tint"
    case offlineIconOnTint = "offline-icon/offline-tint"
    case dangerIconOnTint = "danger-icon/danger-tint"
    /// A failure mark straight on the window: a failed download in a track row.
    case dangerIconOnWindow = "danger-icon/window"
    /// A connected server's status mark, on the window or a grouped form.
    case onlineIconOnWindow = "online-icon/window"
    /// Text and glyphs on an artwork's colour field (DulcetPlayerBackdrop), as on a Listen Now card.
    case primaryTextOnArtworkTint = "primary-text/artwork-tint"
    case secondaryTextOnArtworkTint = "secondary-text/artwork-tint"
    /// A person's initial on their disc (`DulcetPersonDisc`).
    case initialOnBlueDisc = "initial/blue-disc"
    case initialOnGreenDisc = "initial/green-disc"
    case initialOnOrangeDisc = "initial/orange-disc"
    case initialOnPurpleDisc = "initial/purple-disc"
    case initialOnPinkDisc = "initial/pink-disc"
    case initialOnTealDisc = "initial/teal-disc"
#if os(tvOS)
    case accountPromptOnTVWindow = "account-prompt/tv-window"
    case accountPromptOnTVFocus = "account-prompt/tv-focus"
#endif

    var foreground: Color {
        switch self {
        case .primaryTextOnWindow, .primaryTextOnControl, .primaryTextOnOfflineTint,
             .primaryTextOnThinMaterial, .primaryTextOnRegularMaterial:
            .primary
        case .secondaryTextOnWindow, .secondaryTextOnControl, .secondaryTextOnOfflineTint,
             .secondaryTextOnThinMaterial, .secondaryTextOnRegularMaterial:
            .dulcetSecondaryText
        case .accentIconOnWindow, .accentTextOnWindow:
            .dulcetAccent
        case .labelOnAccentFill:
            .dulcetWindow
#if os(iOS)
        case .accentTextOnAccentTint:
            .dulcetAccent
#endif
        case .requestIconOnFill:
            .white
        case .requestedIconOnFill:
            .dulcetRequested
#if os(macOS)
        case .primaryTextOnUnfocusedSelection, .primaryTextOnPlate:
            .primary
        case .secondaryTextOnUnfocusedSelection, .secondaryTextOnPlate:
            .dulcetSecondaryText
        case .accentTextOnSidebarSelection:
            .dulcetAccent
#endif
        case .offlineIconOnTint:
            .dulcetOffline
        case .dangerIconOnTint, .dangerIconOnWindow:
            .dulcetDanger
        case .onlineIconOnWindow:
            .dulcetOnline
        case .primaryTextOnArtworkTint:
            .white
        case .secondaryTextOnArtworkTint:
            .white.opacity(0.88)
        case .initialOnBlueDisc, .initialOnGreenDisc, .initialOnOrangeDisc, .initialOnPurpleDisc, .initialOnPinkDisc,
             .initialOnTealDisc:
            personHue?.letter ?? .primary
#if os(tvOS)
        case .accountPromptOnTVWindow:
            .primary.opacity(0.75)
        case .accountPromptOnTVFocus:
            .black.opacity(0.65)
#endif
        }
    }

    /// Ordered back-to-front to match the pixels under the rendered foreground.
    var backgroundLayers: [AnyShapeStyle] {
        switch self {
        case .primaryTextOnWindow, .secondaryTextOnWindow, .accentIconOnWindow,
             .accentTextOnWindow, .dangerIconOnWindow, .onlineIconOnWindow:
            [AnyShapeStyle(Color.dulcetWindow)]
        case .primaryTextOnControl, .secondaryTextOnControl:
            [
                AnyShapeStyle(Color.dulcetWindow),
                AnyShapeStyle(Color.dulcetControl.opacity(0.52)),
            ]
        case .primaryTextOnThinMaterial, .secondaryTextOnThinMaterial:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(.thinMaterial)]
        case .primaryTextOnRegularMaterial, .secondaryTextOnRegularMaterial:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(.regularMaterial)]
        case .labelOnAccentFill:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetAccent)]
#if os(iOS)
        case .accentTextOnAccentTint:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetAccentTint)]
#endif
        case .requestIconOnFill:
            [AnyShapeStyle(Color.dulcetRequest)]
        case .requestedIconOnFill:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetRequestedFill)]
#if os(macOS)
        case .primaryTextOnUnfocusedSelection, .secondaryTextOnUnfocusedSelection:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetUnfocusedSelection)]
        case .primaryTextOnPlate, .secondaryTextOnPlate:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetPlate)]
        case .accentTextOnSidebarSelection:
            [AnyShapeStyle(Color.dulcetSidebarSelection)]
#endif
        case .offlineIconOnTint:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetOffline.opacity(0.10))]
        case .primaryTextOnOfflineTint, .secondaryTextOnOfflineTint:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetOffline.opacity(0.10))]
        case .dangerIconOnTint:
            [AnyShapeStyle(Color.dulcetWindow), AnyShapeStyle(Color.dulcetDanger.opacity(0.11))]
        case .primaryTextOnArtworkTint, .secondaryTextOnArtworkTint:
            [AnyShapeStyle(DulcetPlayerBackdrop.brightestField)]
        case .initialOnBlueDisc, .initialOnGreenDisc, .initialOnOrangeDisc, .initialOnPurpleDisc, .initialOnPinkDisc,
             .initialOnTealDisc:
            [AnyShapeStyle(personHue?.disc ?? Color.dulcetWindow)]
#if os(tvOS)
        case .accountPromptOnTVWindow:
            [AnyShapeStyle(Color.dulcetWindow)]
        case .accountPromptOnTVFocus:
            [AnyShapeStyle(Color.white)]
#endif
        }
    }

    private var personHue: DulcetPersonHue? { DulcetPersonHue.allCases.first { $0.pair == self } }

    var minimumRatio: Double {
        switch self {
        case .accentIconOnWindow, .offlineIconOnTint, .dangerIconOnTint, .dangerIconOnWindow,
             .onlineIconOnWindow:
            3.0
        default:
            4.5
        }
    }
}

private struct DulcetDisabledDimming: ViewModifier {
    @Environment(\.isEnabled) private var isEnabled
    func body(content: Content) -> some View { content.opacity(isEnabled ? 1 : 0.35) }
}

private struct DulcetRegisteredContrastPairPreferenceKey: PreferenceKey {
    static let defaultValue: Set<DulcetRegisteredContrastPair> = []

    static func reduce(
        value: inout Set<DulcetRegisteredContrastPair>,
        nextValue: () -> Set<DulcetRegisteredContrastPair>
    ) {
        value.formUnion(nextValue())
    }
}

extension Text {
    /// TextField and SecureField require a Text prompt, which cannot carry a View preference.
    /// Keep their explicit foregrounds in the same registered colour/background catalogue.
    func dulcetPromptForeground(_ pair: DulcetRegisteredContrastPair) -> Text {
        foregroundStyle(pair.foreground) // dulcet-contrast-waiver: catalog-applier
    }
}

extension View {
    func dulcetForeground(_ pair: DulcetRegisteredContrastPair) -> some View {
        foregroundStyle(pair.foreground) // dulcet-contrast-waiver: catalog-applier
            .transformPreference(DulcetRegisteredContrastPairPreferenceKey.self) { value in
                value.insert(pair)
            }
    }

    /// For a text button inside a page that sets its own text colour: that colour replaces the
    /// system's, and with it the system's dimming, so a disabled button would look live.
    func dulcetDimsWhenDisabled() -> some View { modifier(DulcetDisabledDimming()) }

    func onDulcetRegisteredContrastPairs(
        perform action: @escaping (Set<DulcetRegisteredContrastPair>) -> Void
    ) -> some View {
        onPreferenceChange(DulcetRegisteredContrastPairPreferenceKey.self, perform: action)
    }

    /// Handles the platform's exit press -- Menu on a remote, Escape on a keyboard.
    ///
    /// On tvOS, a nil action leaves the press to the system. That distinction is load-bearing:
    /// an installed handler consumes Menu whether or not it does anything, and Menu is how a
    /// person leaves a surface for the section bar, so a handler that is present "just in case"
    /// silently removes the way back out.
#if os(macOS)
    func dulcetOnExitCommand(perform action: @escaping () -> Void) -> some View {
        // OBSERVED in the macOS keyboard regression: a permanently installed wrapper around
        // an optional action still received Escape with its initial nil capture after Connect.
        // Keep a nonoptional handler and let it read current connection state when invoked.
        // Why SwiftUI retains that earlier action is not observed; do not assume re-registration
        // or focus routing will refresh it. tvOS must keep its nil-means-unhandled path below.
        onExitCommand(perform: action)
    }
#else
    @ViewBuilder
    func dulcetOnExitCommand(perform action: (() -> Void)?) -> some View {
#if os(tvOS)
        onExitCommand(perform: action)
#else
        self
#endif
    }
#endif

    /// A surface's navigation title. On Apple TV the section bar across the top already names
    /// the section, and the navigation bar floats its copy of the title over the content's top
    /// edge, dimmed, while reserving a tall band under itself (observed: a second Now Playing
    /// above the player, Connection across the server address and Sign Out). So a surface whose
    /// own content carries its name hides the bar; the title stays set on it. A launch surface
    /// keeps its bar -- tests read the launch section from the bar's identifier. Hiding needs
    /// tvOS 18; before it, the inline title is the smaller of the two.
    ///
    /// A kept bar's band is transparent, and giving it a background does nothing (measured on a
    /// tvOS 26.5 simulator: `.toolbarBackground(.visible, for: .navigationBar)` in a signal
    /// colour left the band pixel-identical). So a scrolled surface's content slid under the
    /// band and met the floating title (observed: Connection, focus on the quality choices,
    /// "Connection" across "Connected to navidrome", and a half-line in the seam under the
    /// section bar). `dulcetTVNavigationBarBand` draws an opaque window-coloured band over the
    /// region the bar floats over instead: the stack lays the surface out below that region, so
    /// the band is shifted up by exactly the surface's top safe-area inset. It sits below the
    /// bar itself, so the title still draws on top, and above the content, so whatever scrolls
    /// under is occluded and never meets the title. Resting content begins below the band, so
    /// it is untouched.
    @ViewBuilder
    func dulcetNavigationTitle(_ title: String, keepsTVNavigationBar: Bool = false, tvTitleScrolledAway: Bool = false) -> some View {
#if os(tvOS)
        modifier(DulcetTVNavigationTitle(title: title, keepsBar: keepsTVNavigationBar, scrolledAway: tvTitleScrolledAway))
#else
        navigationTitle(title)
#endif
    }

#if os(tvOS)
    /// The opaque band under a kept Apple TV navigation bar; see ``dulcetNavigationTitle``.
    @ViewBuilder
    private func dulcetTVNavigationBarBand(kept: Bool) -> some View {
        if kept {
            overlay(alignment: .top) {
                GeometryReader { proxy in
                    Color.dulcetWindow
                        .frame(width: proxy.size.width, height: proxy.safeAreaInsets.top)
                        .offset(y: -proxy.safeAreaInsets.top)
                        .accessibilityHidden(true)
                }
            }
        } else {
            self
        }
    }
#endif

    @ViewBuilder
    func dulcetAlternatingRowsDisabled() -> some View {
#if os(macOS)
        alternatingRowBackgrounds(.disabled)
#else
        self
#endif
    }

    /// A plain media control. On iPadOS it answers the pointer as system controls do: artwork
    /// lifts, rows and text highlight.
    @ViewBuilder
    func dulcetMediaButtonStyle(hover: DulcetHoverEffect = .highlight, circular: Bool = false) -> some View {
#if os(tvOS)
        buttonStyle(.borderless).buttonBorderShape(circular ? .circle : .automatic)
#else
        buttonStyle(.plain)
            .dulcetHoverEffect(hover)
#endif
    }

    /// A list row's button style. On a television the borderless style draws nothing behind a
    /// custom label, so a focused row read exactly like its neighbours (observed on Search);
    /// the focused row lifts on the control fill, as a focused shelf tile does.
    @ViewBuilder
    func dulcetRowButtonStyle() -> some View {
#if os(tvOS)
        buttonStyle(DulcetTVFocusedRowButtonStyle())
#else
        dulcetMediaButtonStyle()
#endif
    }

    /// The system focus effect for artwork inside a borderless television button, shaped like the
    /// artwork. Borderless applies its raised Liquid Glass effect to the first image in a label,
    /// which for loaded art is the square bitmap under the rounded clip and for a placeholder is
    /// its symbol: the effect then drew a square backing around the rounded cover. Apple directs
    /// the effect to another subview with `hoverEffect(.highlight)`. Nothing elsewhere.
    /// Moves a tile's caption clear of its artwork while the artwork is lifted: the system's
    /// highlight grows the art from its centre by about 13 percent, into the gap under it. Words
    /// over the artwork rise instead. Goes inside the tile's button label, where focus reaches it. Nothing elsewhere.
    @ViewBuilder
    func dulcetTVClearsLiftedArtwork(width: CGFloat, above: Bool = false) -> some View {
#if os(tvOS)
        modifier(DulcetTVLiftedArtworkClearance(distance: width * (above ? -0.07 : 0.07)))
#else
        self
#endif
    }

    @ViewBuilder
    func dulcetTVArtworkFocusEffect(circular: Bool = false, cornerRadius: CGFloat = DulcetMetrics.artworkCornerRadius) -> some View {
#if os(tvOS)
        if #available(tvOS 18.0, *) {
            contentShape(.hoverEffect, circular
                ? AnyShape(Circle())
                : AnyShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)))
                .hoverEffect(.highlight)
        } else {
            hoverEffect(.highlight)
        }
#else
        self
#endif
    }

    /// The pointer effect for a control whose style draws none of its own. Nothing without a
    /// pointer interaction to attach it to.
    @ViewBuilder
    func dulcetHoverEffect(_ effect: DulcetHoverEffect = .highlight) -> some View {
#if os(iOS)
        switch effect {
        case .highlight: hoverEffect(.highlight)
        case .lift: hoverEffect(.lift)
        }
#else
        self
#endif
    }

    @ViewBuilder
    func dulcetSelectableText() -> some View {
#if os(macOS) || os(iOS)
        textSelection(.enabled)
#else
        self
#endif
    }

    @ViewBuilder
    func dulcetDefaultActionShortcut(_ isDefaultAction: Bool = true) -> some View {
#if os(tvOS)
        self
#else
        if isDefaultAction {
            keyboardShortcut(.defaultAction)
        } else {
            self
        }
#endif
    }

    @ViewBuilder
    func dulcetSecondaryActionStyle() -> some View {
#if os(tvOS)
        buttonStyle(.dulcetProminent)
#else
        buttonStyle(.bordered)
#endif
    }
}

#if os(iOS)
/// A navigation row's own side insets at accessibility sizes, so a one-word name such as
/// "Connections" keeps its width beside the chevron: at the system's insets in the round 11
/// capture it broke as "Connec-tions". Other sizes keep the system's.
private struct DulcetAccessibilityNavigationRowInsets: ViewModifier {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    func body(content: Content) -> some View {
        if dynamicTypeSize.isAccessibilitySize {
            content.listRowInsets(EdgeInsets(top: 11, leading: 16, bottom: 11, trailing: 14))
        } else {
            content
        }
    }
}
#endif

extension View {
    /// See ``DulcetAccessibilityNavigationRowInsets``; nothing outside iOS.
    @ViewBuilder
    func dulcetAccessibilityNavigationRowInsets() -> some View {
#if os(iOS)
        modifier(DulcetAccessibilityNavigationRowInsets())
#else
        self
#endif
    }
}

#if os(iOS)
/// A form row's icon beside its words until the words no longer fit that way: at accessibility
/// sizes the icon sits above them, as Settings stacks its rows, so a name keeps the full width and
/// never breaks inside a word.
struct DulcetStackedAtAccessibilitySizesLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        LabelBody(configuration: configuration)
    }

    private struct LabelBody: View {
        @Environment(\.dynamicTypeSize) private var dynamicTypeSize
        let configuration: Configuration

        var body: some View {
            if dynamicTypeSize.isAccessibilitySize {
                VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                    configuration.icon
                        .dulcetForeground(.accentIconOnWindow)
                    configuration.title
                }
            } else {
                Label(configuration)
            }
        }
    }
}
#endif

struct DulcetArtworkView: View {
    /// What the picture stands for, which decides what is drawn while there is none.
    enum Role {
        case cover, artist
        /// An artist's photo that fills a card. While there is none the card stays plain.
        case photo
    }
    let artwork: DulcetArtwork
    let size: CGFloat
    var muted = false
    var showsBorder = false
    var role: Role = .cover
    var roundsCorners = true
    /// A collection can promote another tile after this account runs out of candidate pictures.
    /// An offline miss is reconsidered when connectivity returns.
    var onNoPicture: ((DulcetArtworkReference) -> Void)? = nil
    /// The picture has arrived. This view holds on to it; the memory cache may drop it at any time.
    var onPicture: (() -> Void)? = nil
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.displayScale) private var displayScale
    @Environment(\.scenePhase) private var scenePhase
    @State private var decodedImage: CGImage?
    @State private var decodedReference: DulcetArtworkReference?
    @State private var operation: (any DulcetArtworkFetchOperation)?
    @State private var loadGeneration = 0
    @State private var retryTask: Task<Void, Never>?
    @State private var loadFinished = false
    /// The last answer was that there is no picture. What stands in for it stays while it is asked for once more.
    @State private var hasNoPicture = false
    /// A lazy grid keeps every tile it has drawn, with its state, long after the tile scrolled
    /// away. A tile out of sight therefore holds no picture: the bounded
    /// ``DulcetArtworkMemoryCache`` keeps the recent ones for the way back.
    @State private var isOnScreen = true
    /// Listen Now builds all of its shelves at once, so its tiles appear together and never
    /// disappear while the page is open. On the Mac a tile far from the visible part of its scroll
    /// view still loads its cover, which saves it on the device, but keeps no pixels of it. On
    /// iPhone and iPad a whole shelf answers for its tiles (`dulcetReleasesFarCovers`).
    @State private var isNearViewport = true
#if os(iOS)
    @Environment(\.dulcetKeepsCovers) private var keepsCovers
#endif

    /// Waits before each retry of a transient failure. A cover fetched while the network was
    /// briefly unusable -- the local-network prompt still up, a Wi-Fi handover -- otherwise stays
    /// a placeholder until the view happens to leave the screen and come back.
    static let transientRetryDelays: [Duration] = [.seconds(2), .seconds(8)]

    var body: some View {
        let image = shownImage
        DulcetArtworkSurface(artwork: artwork, size: size, image: image, role: role, isComing: isComing)
        .onAppear { recordArtworkOutcome(image) }
        .onChange(of: image != nil) { _, _ in recordArtworkOutcome(image) }
        .onChange(of: loadFinished) { _, _ in recordArtworkOutcome(image) }
        .onChange(of: onNoPicture == nil ? false : showsStockPicture, initial: true) { _, stock in
            if stock, let reference = artwork.remoteReference { onNoPicture?(reference) }
        }
        .clipShape(RoundedRectangle(cornerRadius: roundsCorners ? DulcetMetrics.artworkCornerRadius(forSize: size) : 0, style: .continuous))
        .overlay {
            if showsBorder {
                RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
                    .stroke(.white.opacity(0.16), lineWidth: 1)
            } else if roundsCorners, role == .cover {
#if !os(tvOS)
                // A white cover on a white page, or a black one on black, has an edge.
                RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
                    .strokeBorder(Color.dulcetSeparator, lineWidth: 1 / displayScale)
#endif
            }
        }
        .saturation(muted ? 0.28 : 1)
        .accessibilityHidden(true)
        .onAppear {
            isOnScreen = true
            startLoading()
        }
        .onChange(of: loadIdentity) { _, _ in if isOnScreen { startLoading() } }
        .onChange(of: defersRemoteLoad) { _, deferred in if !deferred && isOnScreen { startLoading() } }
        .onDisappear {
            cancelLoading()
            isOnScreen = false
            decodedImage = nil
        }
#if os(iOS)
        .onChange(of: keepsCovers, initial: true) { _, keeps in
            guard keeps != isNearViewport else { return }
            isNearViewport = keeps
            if !keeps {
                decodedImage = nil
            } else if isOnScreen, decodedImage == nil, operation == nil, retryTask == nil || loadFinished {
                startLoading()
            }
        }
#endif
#if os(macOS)
        .onGeometryChange(for: Bool.self) { proxy in
            DulcetViewportReach.contains(CGRect(origin: .zero, size: proxy.size),
                vertical: proxy.bounds(of: .scrollView(axis: .vertical)),
                horizontal: proxy.bounds(of: .scrollView(axis: .horizontal)))
        } action: { near in
            guard near != isNearViewport else { return }
            isNearViewport = near
            if !near {
                decodedImage = nil
            } else if isOnScreen, decodedImage == nil, operation == nil, retryTask == nil || loadFinished {
                startLoading()
            }
        }
#endif
    }

    private var sizeBucket: DulcetArtworkSizeBucket {
        .containing(pixelSize: size * displayScale)
    }

    private var loadIdentity: DulcetArtworkLoadIdentity? {
        artwork.remoteReference.map {
            // Connection arrival retries a placeholder through this identity, using the same
            // loading path as reference/size changes and avoiding a second connection observer.
            DulcetArtworkLoadIdentity(reference: $0, sizeBucket: sizeBucket,
                connected: store.coversArrive,
                revision: store.artworkRevision)
        }
    }

    private var shownImage: Image? {
        guard let image = loadedImage, !isStock(image) else { return nil }
        return Image(decorative: image, scale: displayScale, orientation: .up)
    }

    private var loadedImage: CGImage? {
        guard isOnScreen, isNearViewport, let reference = artwork.remoteReference else { return nil }
        return (decodedReference == reference ? decodedImage : nil)
            ?? store.cachedArtwork(reference, sizeBucket: sizeBucket)
    }

    /// A server's stock "no photo" picture is no picture of this artist or album: the app's own
    /// designed fallback is drawn instead, so every surface has one look.
    private func isStock(_ image: CGImage) -> Bool {
        switch role {
        case .artist, .photo: DulcetStockArtistImage.isStock(image)
        case .cover: DulcetStockAlbumImage.isStock(image)
        }
    }

    /// There may be a picture, and nobody knows yet: neither it nor the word that there is none has come.
    private var isComing: Bool {
        artwork.remoteReference != nil && !showsStockPicture && !hasNoPicture && !(loadFinished && isNearViewport)
    }

    /// The server sent its stock picture for this reference.
    private var showsStockPicture: Bool {
        loadedImage.map(isStock) ?? false
    }

    private func recordArtworkOutcome(_ image: Image?) {
        guard image != nil || loadFinished && isNearViewport else { return }
        let outcome = artwork.remoteReference?.artworkKey ?? "local"
        DulcetUIProofMarkers.record("artwork-\(image == nil ? "placeholder" : "image"):\(outcome)")
    }

    private var defersRemoteLoad: Bool {
        scenePhase == .background && store.librarySession?.isMeteredNetwork == true
    }

    private func startLoading() {
        cancelLoading()
        loadFinished = false
        if decodedReference != artwork.remoteReference {
            decodedImage = nil
            hasNoPicture = false
        }
        decodedReference = artwork.remoteReference
        if let reference = artwork.remoteReference, !reference.isSong,
           let cached = store.cachedArtwork(reference, sizeBucket: sizeBucket, allowingOtherSizes: false) {
            decodedImage = isNearViewport ? cached : nil
            loadFinished = true
            onPicture?()
            return
        }
        guard let reference = artwork.remoteReference else {
            loadFinished = true
            return
        }
        if defersRemoteLoad {
            if let cached = store.cachedArtwork(reference, sizeBucket: sizeBucket) {
                decodedImage = isNearViewport ? cached : nil
            }
            return
        }
        load(attempt: 0)
    }

    private func load(attempt: Int) {
        guard let reference = artwork.remoteReference else { return }
        loadGeneration += 1
        let generation = loadGeneration
        operation = store.loadArtwork(reference, sizeBucket: sizeBucket) { outcome in
            guard generation == loadGeneration else { return }
            operation = nil
            switch outcome {
            case .loaded, .loadedFromOtherSize:
                decodedReference = reference
                hasNoPicture = false
                // A made cover is a picture to show, but a collage looks for a real one first.
                if let onNoPicture, store.isMadeCover(reference) {
                    Task { @MainActor in
                        guard generation == loadGeneration else { return }
                        onNoPicture(reference)
                    }
                }
                if let cached = store.cachedArtwork(reference, loadedAs: outcome, requested: sizeBucket) {
                    decodedImage = isNearViewport ? cached : nil
                    loadFinished = true
                    onPicture?()
                    return
                }
                // A source without a memory cache hands over bytes only; they are decoded off the
                // main actor too.
                guard let data = outcome.imageData else { return }
                let bucket = sizeBucket
                retryTask = Task { @MainActor in
                    let image = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: bucket.rawValue)
                    guard !Task.isCancelled, generation == loadGeneration else { return }
                    decodedImage = isNearViewport ? image : nil
                    loadFinished = true
                    if image != nil { onPicture?() }
                }
            case .failed where attempt < Self.transientRetryDelays.count:
                // Only a transient failure is retried; `.unavailable` means there is no cover.
                let delay = Self.transientRetryDelays[attempt]
                retryTask = Task { @MainActor in
                    try? await Task.sleep(for: delay)
                    guard !Task.isCancelled, generation == loadGeneration else { return }
                    load(attempt: attempt + 1)
                }
            case .unavailable, .failed:
                loadFinished = true
                hasNoPicture = true
                if let onNoPicture {
                    Task { @MainActor in
                        guard generation == loadGeneration else { return }
                        onNoPicture(reference)
                    }
                }
            case .cancelled:
                loadFinished = true
            }
        }
    }

    private func cancelLoading() {
        loadGeneration += 1
        loadFinished = false
        retryTask?.cancel()
        retryTask = nil
        operation?.cancel()
        operation = nil
    }
}

#if os(iOS)
private struct DulcetKeepsCoversKey: EnvironmentKey {
    static let defaultValue = true
}

extension EnvironmentValues {
    /// False inside a shelf far from the visible part of its page.
    var dulcetKeepsCovers: Bool {
        get { self[DulcetKeepsCoversKey.self] }
        set { self[DulcetKeepsCoversKey.self] = newValue }
    }
}

private struct DulcetFarCoverRelease: ViewModifier {
    @State private var near = true
    func body(content: Content) -> some View {
        content
            .environment(\.dulcetKeepsCovers, near)
            .onGeometryChange(for: Bool.self) { proxy in
                DulcetViewportReach.contains(CGRect(origin: .zero, size: proxy.size),
                    vertical: proxy.bounds(of: .scrollView(axis: .vertical)), horizontal: nil)
            } action: { near = $0 }
    }
}
#endif

extension View {
    /// A shelf of a page that builds all its shelves at once: its covers are given back while the
    /// shelf is more than half a screen away. One measurement per shelf, not one per tile.
    @ViewBuilder func dulcetReleasesFarCovers() -> some View {
#if os(iOS)
        modifier(DulcetFarCoverRelease())
#else
        self
#endif
    }
}

/// Whether a tile is in, or within half a viewport of, the visible part of the scroll views around it.
enum DulcetViewportReach {
    /// `vertical` and `horizontal` are the nearest scroll views' visible bounds in the tile's own
    /// coordinates; nil where nothing scrolls that way.
    static func contains(_ tile: CGRect, vertical: CGRect?, horizontal: CGRect?) -> Bool {
        if let vertical, vertical.height > 0,
           tile.maxY < vertical.minY - vertical.height / 2 || tile.minY > vertical.maxY + vertical.height / 2 { return false }
        if let horizontal, horizontal.width > 0,
           tile.maxX < horizontal.minX - horizontal.width / 2 || tile.minX > horizontal.maxX + horizontal.width / 2 { return false }
        return true
    }
}

/// A square whose picture can come and go without anything around it being laid out again.
///
/// A cover gives its picture back when its row leaves the screen. While the picture was part of the
/// row's layout, a lazy stack that had just dropped a row past the edge laid itself out again for
/// that change, took the row back in, was changed again by the picture returning, dropped the row,
/// and never came to rest: one processor core for as long as the page was open.
struct DulcetPictureSquare<Picture: View>: View {
    let size: CGFloat
    @ViewBuilder let picture: Picture

    var body: some View {
        Color.clear
            .frame(width: size, height: size)
            .overlay { ZStack { picture } }
    }
}

/// Draws real server art, a quiet tile while it is on its way, or Dulcet's designed cover where there is none.
/// The designed one looks like an album's own cover, so drawn while loading it was a wrong picture first.
struct DulcetArtworkSurface: View {
    let artwork: DulcetArtwork
    let size: CGFloat
    let image: Image?
    var role: DulcetArtworkView.Role = .cover
    var isComing = false

    var body: some View {
        DulcetPictureSquare(size: size) {
            if let image {
                image
                    .resizable()
                    .interpolation(.high)
                    .scaledToFill()
                    .frame(width: size, height: size)
            } else if role == .photo {
                Rectangle().fill(.fill.tertiary)
            } else if role == .artist {
                quietTile(symbol: "music.mic")
            } else if isComing {
                quietTile(symbol: "music.note")
            } else {
                placeholder
            }
        }
    }

    /// An artist with no picture, or a cover still to come: the system's grey and a dim symbol as in Music,
    /// quieter than anything the person can act on, in light and dark alike.
    @ViewBuilder
    private func quietTile(symbol: String) -> some View {
        Color.gray.opacity(0.26)
        Image(systemName: symbol)
            .font(.system(size: max(14, size * 0.42), weight: .regular))
            .foregroundStyle(Color.gray.opacity(0.72)) // dulcet-contrast-waiver: decorative-artwork
            .accessibilityHidden(true)
    }

    @ViewBuilder
    private var placeholder: some View {
        RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
            .fill(
                LinearGradient(
                    colors: artwork.palette.colors,
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                )
            )

        Circle()
            .fill(.white.opacity(0.18))
            .frame(width: size * 0.72, height: size * 0.72)
            .offset(x: size * 0.22, y: -size * 0.20)

        RoundedRectangle(cornerRadius: size * 0.08, style: .continuous)
            .fill(.black.opacity(0.16))
            .frame(width: size * 0.68, height: size * 0.22)
            .rotationEffect(.degrees(artwork.rotation))
            .offset(x: -size * 0.16, y: size * 0.20)

        Image(systemName: artwork.symbolName)
            .font(.system(size: max(18, size * 0.23), weight: .medium))
            .symbolRenderingMode(.hierarchical)
            .foregroundStyle(.white.opacity(0.94)) // dulcet-contrast-waiver: decorative-artwork
            .accessibilityHidden(true)
    }
}

private struct DulcetArtworkLoadIdentity: Hashable {
    let reference: DulcetArtworkReference
    let sizeBucket: DulcetArtworkSizeBucket
    let connected: Bool
    let revision: Int
}

struct DulcetStatusDot: View {
    let color: Color

    var body: some View {
        Circle()
            .fill(color)
            .frame(width: 8, height: 8)
            .overlay(Circle().stroke(.white.opacity(0.45), lineWidth: 1))
            .accessibilityHidden(true)
    }
}

extension DulcetArtworkPalette {
    var colors: [Color] {
        switch self {
        case .indigoCoral: [Color(red: 0.18, green: 0.24, blue: 0.55), Color(red: 0.89, green: 0.34, blue: 0.34)]
        case .mossGold: [Color(red: 0.16, green: 0.34, blue: 0.28), Color(red: 0.84, green: 0.62, blue: 0.18)]
        case .plumIce: [Color(red: 0.38, green: 0.18, blue: 0.46), Color(red: 0.43, green: 0.72, blue: 0.83)]
        case .oceanMint: [Color(red: 0.08, green: 0.34, blue: 0.52), Color(red: 0.36, green: 0.78, blue: 0.62)]
        case .emberRose: [Color(red: 0.46, green: 0.16, blue: 0.12), Color(red: 0.90, green: 0.41, blue: 0.57)]
        case .duskLavender: [Color(red: 0.15, green: 0.18, blue: 0.35), Color(red: 0.64, green: 0.49, blue: 0.82)]
        case .slateApricot: [Color(red: 0.23, green: 0.29, blue: 0.34), Color(red: 0.91, green: 0.58, blue: 0.35)]
        case .tealSun: [Color(red: 0.03, green: 0.39, blue: 0.40), Color(red: 0.90, green: 0.73, blue: 0.18)]
        }
    }
}

private extension DulcetArtwork {
    var rotation: Double {
        let value = seed.unicodeScalars.reduce(0) { ($0 + Int($1.value)) % 31 }
        return Double(value - 15)
    }

    var symbolName: String {
        let symbols = ["waveform", "music.note", "dot.radiowaves.left.and.right", "circle.hexagongrid"]
        let value = seed.unicodeScalars.reduce(0) { ($0 + Int($1.value)) % symbols.count }
        return symbols[value]
    }
}

extension Duration {
    var dulcetSeconds: Double {
        let components = self.components
        return Double(components.seconds) + Double(components.attoseconds) / 1e18
    }

    var dulcetDuration: String {
        let wholeSeconds = max(0, components.seconds)
        let hours = wholeSeconds / 3600
        let minutes = (wholeSeconds % 3600) / 60
        let seconds = wholeSeconds % 60
        if hours > 0 {
            return String(format: "%lld:%02lld:%02lld", hours, minutes, seconds)
        }
        return String(format: "%lld:%02lld", minutes, seconds)
    }
}

extension Optional where Wrapped == Duration {
    var dulcetDuration: String { self?.dulcetDuration ?? DulcetStrings.readerTrackDurationUnknown }
}

enum DulcetHoverEffect {
    /// A tint behind a row, a link or an icon control.
    case highlight
    /// Artwork rising toward the pointer, for a card that is mostly image.
    case lift
}

#if os(tvOS)
private struct DulcetTVLiftedArtworkClearance: ViewModifier {
    let distance: CGFloat
    @Environment(\.isFocused) private var isFocused

    func body(content: Content) -> some View {
        content
            .offset(y: isFocused ? distance : 0)
            .animation(.easeOut(duration: 0.16), value: isFocused)
    }
}

/// How a remote-focused row reads, as a row in the system's own apps does: a white plate with dark
/// words, lifted toward the viewer with a soft shadow.
///
/// A page's row draws nothing at rest and its plate overhangs the page's inset, so its words stay
/// on the same leading edge as the headings and tiles around it. A form's row keeps a faint plate
/// at rest, with its words inset inside it. In a column beside a page, the row whose page shows does.
struct DulcetTVFocusedRowButtonStyle: ButtonStyle {
    enum Placement: Equatable { case page, form, column(isChosen: Bool) }
    /// How far a row's plate reaches past its words.
    static let plateInset: CGFloat = 24
    var placement: Placement = .page
    var keepsFocusAppearance = false

    func makeBody(configuration: Configuration) -> some View {
        Plate(configuration: configuration, placement: placement, keepsFocusAppearance: keepsFocusAppearance)
    }

    private struct Plate: View {
        let configuration: Configuration
        let placement: Placement
        let keepsFocusAppearance: Bool
        @Environment(\.isFocused) private var isFocused
        @Environment(\.colorScheme) private var pageScheme

        private var showsFocus: Bool { isFocused || keepsFocusAppearance }

        private var restingPlate: Double {
            switch placement {
            case .page, .column(isChosen: false): 0
            case .form: 0.09
            case .column(isChosen: true): 0.14
            }
        }

        var body: some View {
            configuration.label
                // Dark words on the white plate when focused; the page's own at rest.
                .environment(\.colorScheme, showsFocus ? .light : pageScheme)
                .padding(.horizontal, DulcetTVFocusedRowButtonStyle.plateInset)
                .background(
                    showsFocus ? Color.white : Color.primary.opacity(restingPlate),
                    in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                )
                .padding(.horizontal, placement == .page ? -DulcetTVFocusedRowButtonStyle.plateInset : 0)
                .scaleEffect(showsFocus ? 1.015 : 1)
                // Grouped, so the shadow falls from the plate alone and not from each word on it.
                .compositingGroup()
                .shadow(color: .black.opacity(showsFocus ? 0.45 : 0), radius: showsFocus ? 16 : 0, y: showsFocus ? 8 : 0)
                .modifier(DulcetTVPressLook(isPressed: configuration.isPressed))
                .animation(.easeOut(duration: 0.16), value: showsFocus)
        }
    }
}

/// A control is dimmed while Select is down. A long press that opens a menu never ends for the button (OBSERVED on tvOS 27.0
/// with a remote's own events: the row stayed dim), so the look also goes when the remote leaves.
struct DulcetTVPressLook: ViewModifier {
    let isPressed: Bool
    @Environment(\.isFocused) private var isFocused
    @State private var isDown = false

    func body(content: Content) -> some View {
        content
            .opacity(isDown ? 0.7 : 1)
            .onChange(of: isPressed) { _, pressed in isDown = pressed }
            .onChange(of: isFocused) { isDown = false }
    }
}
#endif

#endif

#if os(tvOS)
/// A page's name in Apple TV's bar. Beside Library's column a page has it on its own first line instead.
private struct DulcetTVNavigationTitle: ViewModifier {
    @Environment(\.dulcetStandsBesideColumn) private var standsBesideColumn
    let title: String
    let keepsBar: Bool
    let scrolledAway: Bool

    func body(content: Content) -> some View {
        let isShown = keepsBar && !standsBesideColumn
        let titled = content.navigationTitle(title).toolbarTitleDisplayMode(.inline)
            .modifier(DulcetTVPageTitle(title: title, isShown: isShown, scrolledAway: scrolledAway))
        if #available(tvOS 18.0, *) {
            titled.toolbarVisibility(isShown ? .automatic : .hidden, for: .navigationBar)
        } else {
            titled
        }
    }
}

/// The one title of a kept Apple TV bar. The system draws an inline title dimmed, nearly unreadable
/// on the window colour; Settings' page titles are primary.
private struct DulcetTVPageTitle: ViewModifier {
    let title: String
    let isShown: Bool
    /// The bar stays pinned while its page scrolls, so its title leaves with the page's top rather
    /// than sitting over the rows passing under it. The bar itself stays, so the page keeps its name.
    var scrolledAway = false

    @ViewBuilder func body(content: Content) -> some View {
        if isShown {
            content.toolbar {
                ToolbarItem(placement: .principal) {
                    Text(title)
                        .font(.title2.weight(.semibold))
                        .opacity(scrolledAway ? 0 : 1)
                        .animation(.easeOut(duration: 0.16), value: scrolledAway)
                        .accessibilityAddTraits(.isHeader)
                }
            }
        } else {
            content
        }
    }
}
#endif
