package com.legitimateapps.dulcet.tv

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.dp

/*
 * Android TV's layout tokens, for a 960 x 540 dp screen. A layout value in a TV screen file is one of these, never a
 * literal; a value no token fits gets a token here, with its role, in the same change. Type and colour stay in
 * TvRestyle.kt. Each token's KDoc names its role.
 *
 * The keyline rule the whole TV app follows: page content starts at [TV_PAGE_GUTTER] (56 dp, inside the 48 dp overscan
 * margin). A list row's focus surface spans the content column from that gutter, and tv-material draws the row's ink
 * [TV_ROW_INSET] (16 dp) further in. Every non-row element in a list column -- heading, footer, note, standalone button
 * -- takes [tvInkColumn] so it starts on that same ink line. Rows never bleed out into the gutter instead: that would put
 * a focus surface at 40 dp, inside the overscan margin.
 */

/** The TV spacing scale. 4 and 12 are for optical pairs inside one component, not for page layout. */
internal object TvSpacing {
    /** Inside one control group: an icon to its label, a title to its supporting line. */
    val xs = 4.dp
    /** Between related lines; a page notice's top; a page title to its subtitle. */
    val s = 8.dp
    /** Between the cards of a shelf or grid. */
    val m = 12.dp
    /** Between the rows of a settings page; a page header to its actions; a dialog's title to its body. */
    val l = 16.dp
    /** A page's top; a header to its content; a dialog's padding; before an action group. */
    val xl = 24.dp
    /** Above a section heading inside a page (Favorites, detail sections). */
    val xxl = 32.dp
    /** Room for a full empty state under a title. */
    val xxxl = 48.dp
}

/**
 * The overscan-safe area of a 10-foot screen: 5% of a 960 x 540 dp display, about 48 dp at the
 * sides and 27 dp at the top and bottom. Every TV page keeps its content inside it.
 */
internal val TV_SAFE_HORIZONTAL = 48.dp
internal val TV_SAFE_VERTICAL = 27.dp

/** Start and end padding of every page's content, a step inside the overscan margin. */
internal val TV_PAGE_GUTTER = 56.dp

/** A page's top padding under the tab bar. */
internal val TV_PAGE_TOP = TvSpacing.xl

/**
 * A TV page's bottom padding: the overscan margin and no more. It is also how far past its last row the page can scroll,
 * so with this a page whose last row just crosses the margin moves by that overlap, and its title stays where it was.
 */
internal val TV_PAGE_BOTTOM = TV_SAFE_VERTICAL

/** A page's content padding: the gutter at the sides, [TV_PAGE_TOP] above, [TV_PAGE_BOTTOM] (plus [extraBottom]) below. */
internal fun tvPagePadding(extraBottom: Dp = 0.dp): PaddingValues =
    PaddingValues(start = TV_PAGE_GUTTER, top = TV_PAGE_TOP, end = TV_PAGE_GUTTER, bottom = TV_PAGE_BOTTOM + extraBottom)

/**
 * tv-material `ListItem`'s inner horizontal padding (`ListItemDefaults.ContentPadding`, 16 dp): where a row's ink starts
 * inside its focus surface. Headings, notes and footers take it so they share the rows' ink column ([tvInkColumn]).
 */
internal val TV_ROW_INSET = 16.dp

/** tv-material `ListItem`'s gap from its leading content to its headline (`LeadingContentEndPadding`, 8 dp). */
internal val TV_ROW_LEADING_GAP = 8.dp

/** Puts a heading, footer, note or standalone button on the same ink column as row text. Rows never bleed instead. */
internal fun Modifier.tvInkColumn(): Modifier = padding(start = TV_ROW_INSET)

/** Row art: songs, playlists in a chooser, and a dialog header's cover. The queue keeps `QUEUE_ROW_ARTWORK_DP`. */
internal const val TV_ROW_ART_REQUEST = 56
internal val TV_ROW_ART = TV_ROW_ART_REQUEST.dp

/** The New playlist tile in Add to playlist: a 64 dp tile with a 32 dp glyph. */
internal const val TV_ADD_ART_REQUEST = 64
internal val TV_ADD_ART = TV_ADD_ART_REQUEST.dp

/** The glyph in the New playlist tile. */
internal val TV_ADD_ART_ICON = 32.dp

/** Minimum heights for fixed rows in the scrollable dialog lists. */
internal val TV_MENU_ROW_MIN = 56.dp
internal val TV_CHOICE_ROW_MIN = 44.dp

/** Match tv-material's minimum leading slot, with its standard 24 dp action glyph. */
internal val TV_MENU_LEADING_SLOT = 32.dp
internal val TV_MENU_ICON = 24.dp

/** Equal slots above and below an overflowing dialog list. */
internal val TV_DIALOG_CUE_BAND = 24.dp
internal val TV_DIALOG_CUE_ICON = 20.dp

/** The reserved width for a song number and for each of the trailing song-row icons. */
internal val TV_TRACK_SLOT = 48.dp

/** Ranked song lists reserve this width before the cover. */
internal val TV_TRACK_RANK_SLOT = 28.dp

/**
 * Unavailable song ink stays subdued while the row takes focus. Combined with the caption opacity,
 * this keeps focused supporting text above 4.5:1.
 */
internal const val TV_UNAVAILABLE_TRACK_ALPHA = 0.80f

/** One line of [this] style in dp at the current font scale. */
internal fun TextStyle.lineDp(density: Density): Dp = with(density) {
    (if (lineHeight.isSpecified) lineHeight else fontSize * 1.4f).toDp()
}

/** Cover size in Now Playing, shared by its display and image request. */
internal const val TV_PLAYER_COVER_REQUEST = 300

/** Cover column with a little extra room before the control column. */
internal val TV_PLAYER_COVER_COLUMN = 320.dp

/** Height to keep for the player face before allocating room to the queue preview. */
internal val TV_PLAYER_FACE_MIN_HEIGHT = 348.dp

/** Artwork on a detail page; a notice takes some of the album art's room. */
internal const val TV_DETAIL_ART = 160
internal const val TV_ALBUM_NOTICE_ART = 136

/** The fixed column for album artwork, metadata and actions beside the song list. */
internal val TV_ALBUM_HEADER_WIDTH = 384.dp

/** Common grid and form control shapes. */
internal val TV_CARD_RADIUS = 12.dp
internal val TV_GENRE_PICTURE = 44.dp

/** The two-column genre grid and the vertical breathing room around a genre name. */
internal val TV_GENRE_TILE_WIDTH = 320.dp
internal val TV_GENRE_CARD_PADDING = 28.dp
internal val TV_CONTROL_RADIUS = 8.dp
internal val TV_CARD_FOCUS_BORDER = 3.dp

/** The shared circle glyph occupies this fraction of the artwork diameter. */
internal const val TV_ARTIST_GLYPH_FRACTION = 0.28f

/** Toolbar controls on one line -- chips, dropdowns, actions -- share this height. */
internal val TV_CONTROL_HEIGHT = 40.dp
internal val TV_CONTROL_ICON = 20.dp

/** The request of a streaming service's song in the player: as high as the controls beside it, and wider than they are. */
internal val TV_REQUEST_WIDTH = 60.dp

/** Diameter of the dots around Discovery before a service is connected. */
internal val TV_DISCOVERY_DOT = 2.dp

/** The circle on a station's tile that says it plays, is paused or starts. */
internal val TV_STATION_BADGE = 32.dp

/** The common top edge of the TV connect heading and form. */
internal val TV_CONNECT_TOP = 40.dp

/** Room for two equal-width connect actions, including the progress icon and busy label. */
internal val TV_CONNECT_ACTIONS_WIDTH = 320.dp

/** Stroke of the circular progress indicator in the TV connect action. */
internal val TV_CONNECT_PROGRESS_STROKE = 2.dp

/** The optical gap from a TV field's external label to its outline. */
internal val TV_FIELD_LABEL_GAP = 6.dp

/** The focus stroke of a TV form control, also used for field errors. */
internal val TV_FORM_FOCUS_STROKE = 2.dp

/** A playlist filter leaves enough room to see the search as it is typed. */
internal val TV_PLAYLIST_FILTER_WIDTH = 320.dp

/** The inner padding of every dialog, owned by [TvDialogShell]; callers cannot set their own. */
internal val TV_DIALOG_PADDING = TvSpacing.xl

/** A form, or a message with three answers: a title, a body or fields, and a row of buttons. */
internal val TV_DIALOG_WIDTH = 640.dp

/**
 * A list of choices, a menu or a two-answer confirm: narrower, so a radio sits near its label and a body line stays
 * near 60 characters.
 */
internal val TV_DIALOG_WIDTH_LIST = 520.dp

/** The empty-state glyph's box; glyphs are outlined so their ink weight matches across states. */
internal val TV_EMPTY_ICON = 48.dp

/** The widest an empty state's hint runs, about 60 characters, so it breaks into two balanced lines at most. */
internal val TV_EMPTY_HINT_MAX = 520.dp

/**
 * Where an empty state starts under a filter's chips: the chips already part it from the title, and at
 * the full 48 dp its action falls inside the bottom room, so focusing it would move the page.
 */
internal val TV_EMPTY_UNDER_CHIPS = 36.dp

/** The chevron that says more of a page or menu lies below. */
internal val TV_SCROLL_CUE = 32.dp

/**
 * The band at the foot of a scrolling page that its chevron sits in: rows passing under it fade out, so the chevron is
 * never drawn over a row's words.
 */
internal val TV_SCROLL_CUE_BAND = 48.dp

/** Between the tiles of a shelf. */
internal val TV_SHELF_GAP = 20.dp

/** A shelf tile's width on a page at rest. */
internal const val TV_SHELF_TILE = 180

/**
 * A shelf tile's width under a page notice. The notice takes space from artwork so the fixed
 * header and shelf spacing can stay in place and a two-line caption fits above the bottom fade.
 */
internal const val TV_NOTICE_SHELF_TILE = 136

/**
 * A focused card grows by half its excess width on each side, and the first column sits 56 dp in from
 * the screen edge: tv-material's 1.1 took a 200 dp cover to 46 dp, inside the 48 dp safe margin. 1.05 keeps
 * a 180 to 200 dp cover within 5 dp of growth, while wide genre tiles add a small inset for the same growth.
 */
internal const val TV_CARD_FOCUS_SCALE = 1.05f

/** The two-pane roots' left rail width (Library, Browse), gutter included. */
internal val TV_RAIL_WIDTH = 300.dp

/** The gap between a two-pane root's rail and its content pane. */
internal val TV_PANE_GAP = TvSpacing.xl

/** The square code on a new television's first page, read from the couch by a phone's camera. */
internal val TV_JOIN_SQUARE = 168.dp

/** A phone scans this from across the room on the full Streaming Services page. */
internal val TV_SERVICES_SQUARE = 272.dp

/** Overlapping covers on the Streaming Services page and on the player. */
internal const val TV_SERVICES_COVER = 80
internal const val TV_HINT_COVER = 44

/** The words and digits of Add a device: a line's length, not the page's. */
internal val TV_JOIN_TEXT = 640.dp
