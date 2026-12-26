package com.legitimateapps.dulcet.ui

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Media glyphs on the standard 24-unit Material grid, drawn here to avoid an extended icon artifact. */
public object DulcetIcons {
    public val Play: ImageVector = icon("Play", "M8 5v14l11-7z")
    public val Pause: ImageVector = icon("Pause", "M6 19h4V5H6v14zm8-14v14h4V5h-4z")
    public val SkipNext: ImageVector = icon("SkipNext", "M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z")
    public val SkipPrevious: ImageVector = icon("SkipPrevious", "M6 6h2v12H6zm3.5 6l8.5 6V6z")
    public val Shuffle: ImageVector = icon("Shuffle",
        "M10.59 9.17L5.41 4 4 5.41l5.17 5.17 1.42-1.41zM14.5 4l2.04 2.04L4 18.59 5.41 20 17.96 7.46 20 9.5V4h-5.5zm.33 9.41l-1.41 1.41 3.13 3.13L14.5 20H20v-5.5l-2.04 2.04-3.13-3.13z")
    public val Repeat: ImageVector = icon("Repeat", "M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4z")
    public val RepeatOne: ImageVector = icon("RepeatOne",
        "M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4zm-4-2V9h-1l-2 1v1h1.5v4H13z")
    /** Two levels crossing with no arrowheads: one track fading out as the next fades in, not Shuffle's crossed arrows. */
    public val Crossfade: ImageVector = icon("Crossfade",
        "M3 6h3l15 9.5V18h-3L3 8.5zM21 6h-3L3 15.5V18h3l15-9.5z")
    public val Genre: ImageVector = icon("Genre",
        "M17.63 5.84C17.27 5.33 16.67 5 16 5L5 5.01C3.9 5.01 3 5.9 3 7v10c0 1.1.9 1.99 2 1.99L16 19c.67 0 1.27-.33 1.63-.84L22 12l-4.37-6.16z")
    public val PushPin: ImageVector = icon("PushPin",
        "M16 9V4h1c.55 0 1-.45 1-1s-.45-1-1-1H7c-.55 0-1 .45-1 1s.45 1 1 1h1v5c0 1.66-1.34 3-3 3v2h5.97v7l1 1 1-1v-7H19v-2c-1.66 0-3-1.34-3-3z")
    public val Folder: ImageVector = icon("Folder",
        "M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z")
    public val QueueMusic: ImageVector = icon("QueueMusic",
        "M15 6H3v2h12V6zm0 4H3v2h12v-2zM3 16h8v-2H3v2zM17 6v8.18c-.31-.11-.65-.18-1-.18-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3V8h3V6h-5z")
    public val Home: ImageVector = icon("Home", "M10 20v-6h4v6h5v-8h3L12 3 2 12h3v8z")
    public val LibraryMusic: ImageVector = icon("LibraryMusic",
        "M20 2H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm-2 5h-3v5.5c0 1.38-1.12 2.5-2.5 2.5S10 13.88 10 12.5s1.12-2.5 2.5-2.5c.57 0 1.08.19 1.5.51V5h4v2zM4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6z")
    public val Album: ImageVector = icon("Album",
        "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 14.5c-2.49 0-4.5-2.01-4.5-4.5S9.51 7.5 12 7.5s4.5 2.01 4.5 4.5-2.01 4.5-4.5 4.5zm0-5.5c-.55 0-1 .45-1 1s.45 1 1 1 1-.45 1-1-.45-1-1-1z")
    public val MusicNote: ImageVector = icon("MusicNote",
        "M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z")
    public val Person: ImageVector = icon("Person",
        "M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z")
    public val Share: ImageVector = icon("Share",
        "M18 2a3 3 0 1 1-1.98 5.25L8.94 11.2a3 3 0 0 1 0 1.6l7.08 3.95A3 3 0 1 1 15 19l.06-.5-7.18-4A3 3 0 1 1 7.88 9.5l7.18-4L15 5a3 3 0 0 1 3-3z")
    public val Search: ImageVector = icon("Search",
        "M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z")
    public val Close: ImageVector = icon("Close",
        "M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")
    public val ExpandMore: ImageVector = icon("ExpandMore", "M16.59 8.59L12 13.17 7.41 8.59 6 10l6 6 6-6z")
    public val ArrowBack: ImageVector = icon("ArrowBack", "M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z")
    public val Refresh: ImageVector = icon("Refresh",
        "M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-7.99 8s3.57 8 7.99 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z")
    public val Sync: ImageVector = icon("Sync",
        "M12 6V3L8 7l4 4V8c2.76 0 5 2.24 5 5 0 .9-.24 1.73-.68 2.45l1.46 1.46A6.96 6.96 0 0 0 19 13c0-3.87-3.13-7-7-7zm-5 7c0-.9.24-1.73.68-2.45L6.22 9.09A6.96 6.96 0 0 0 5 13c0 3.87 3.13 7 7 7v3l4-4-4-4v3c-2.76 0-5-2.24-5-5z")
    public val ChevronRight: ImageVector = icon("ChevronRight", "M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z")
    /** A favourite (filled) and not a favourite (outlined): the heart, as every music app shows it. */
    public val Favourite: ImageVector = icon("Favourite",
        "M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z")
    public val FavouriteBorder: ImageVector = icon("FavouriteBorder",
        "M16.5 3c-1.74 0-3.41.81-4.5 2.09C10.91 3.81 9.24 3 7.5 3 4.42 3 2 5.42 2 8.5c0 3.78 3.4 6.86 8.55 11.54L12 21.35l1.45-1.32C18.6 15.36 22 12.28 22 8.5 22 5.42 19.58 3 16.5 3zm-4.4 15.55l-.1.1-.1-.1C7.14 14.24 4 11.39 4 8.5 4 6.5 5.5 5 7.5 5c1.54 0 3.04.99 3.57 2.36h1.87C13.46 5.99 14.96 5 16.5 5c2 0 3.5 1.5 3.5 3.5 0 2.89-3.14 5.74-7.9 10.05z")
    /** A star of a rating: filled up to the rating, outlined beyond it. */
    public val Star: ImageVector = icon("Star", "M12 17.27L18.18 21l-1.64-7.03L22 9.24l-7.19-.61L12 2 9.19 8.63 2 9.24l5.46 4.73L5.82 21z")
    public val StarBorder: ImageVector = icon("StarBorder",
        "M22 9.24l-7.19-.62L12 2 9.19 8.63 2 9.24l5.46 4.73L5.82 21 12 17.27 18.18 21l-1.63-7.03L22 9.24zM12 15.4l-3.76 2.27 1-4.28-3.32-2.88 4.38-.38L12 6.1l1.71 4.04 4.38.38-3.32 2.88 1 4.28L12 15.4z")
    public val PlaylistAdd: ImageVector = icon("PlaylistAdd",
        "M14 10H2v2h12v-2zm0-4H2v2h12V6zm4 8v-4h-2v4h-4v2h4v4h2v-4h4v-2h-4zM2 16h8v-2H2v2z")
    public val PlaylistPlay: ImageVector = icon("PlaylistPlay",
        "M19 9H2v2h17V9zm0-4H2v2h17V5zM2 15h13v-2H2v2zm15-2v6l5-3-5-3z")
    /** A wish: a bookmark ribbon, distinct from the favourite heart and the library plus. */
    public val Wish: ImageVector = icon("Wish",
        "M17 3H7c-1.1 0-2 .9-2 2v16l7-3 7 3V5c0-1.1-.9-2-2-2z")
    /** Asks for music the server doesn't have: an arrow down to a line, where Download's means this device. */
    public val Request: ImageVector = icon("Request", "M16 13h-3V3h-2v10H8l4 4 4-4zM4 19v2h16v-2H4z")
    /** Asked for: the line has turned into dots until the music is there. */
    public val Requested: ImageVector = icon("Requested",
        "M16 13h-3V3h-2v10H8l4 4 4-4zM5.5 18.5a1.5 1.5 0 1 0 0 3 1.5 1.5 0 1 0 0-3zM12 18.5a1.5 1.5 0 1 0 0 3 1.5 1.5 0 1 0 0-3zM18.5 18.5a1.5 1.5 0 1 0 0 3 1.5 1.5 0 1 0 0-3z")
    public val FilterList: ImageVector = icon("FilterList",
        "M10 18h4v-2h-4v2zM3 6v2h18V6H3zm3 7h12v-2H6v2z")
    public val Add: ImageVector = icon("Add", "M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z")
    /** Browse, the whole catalog: a grid of covers, distinct from Search's magnifier. */
    public val Browse: ImageVector = icon("Browse",
        "M3 3v8h8V3H3zm6 6H5V5h4v4zm-6 4v8h8v-8H3zm6 6H5v-4h4v4zm4-16v8h8V3h-8zm6 6h-4V5h4v4zm-6 4v8h8v-8h-8zm6 6h-4v-4h4v4z")
    public val MoreVert: ImageVector = icon("MoreVert",
        "M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z")
    public val Edit: ImageVector = icon("Edit",
        "M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34a.9959.9959 0 0 0-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z")
    public val Delete: ImageVector = icon("Delete", "M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z")
    public val ArrowUp: ImageVector = icon("ArrowUp", "M7.41 15.41L12 10.83l4.59 4.58L18 14l-6-6-6 6z")
    public val ArrowDown: ImageVector = icon("ArrowDown", "M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6z")
    public val Remove: ImageVector = icon("Remove", "M19 13H5v-2h14v2z")
    public val Check: ImageVector = icon("Check", "M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z")
    public val Download: ImageVector = icon("Download", "M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z")
    public val DownloadDone: ImageVector = icon("DownloadDone", "M5 18h14v2H5v-2zm4.6-2.7L5 10.7l2-1.9 2.6 2.6L17 4l2 2-9.4 9.3z")
    public val Lyrics: ImageVector = icon("Lyrics",
        "M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zM6 9h12v2H6V9zm8 5H6v-2h8v2zm4-6H6V6h12v2z")
    public val Dns: ImageVector = icon("Dns",
        "M3 4h18v6H3V4zm2 2v2h2V6H5zm-2 8h18v6H3v-6zm2 2v2h2v-2H5zm6-10h8v2h-8V6zm0 8h8v2h-8v-2z")
    public val Phone: ImageVector = icon("Phone",
        "M17 1H7c-1.1 0-2 .9-2 2v18c0 1.1.9 2 2 2h10c1.1 0 2-.9 2-2V3c0-1.1-.9-2-2-2zm0 18H7V5h10v14z")
    public val Tablet: ImageVector = icon("Tablet",
        "M19 1H5c-1.1 0-2 .9-2 2v18c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V3c0-1.1-.9-2-2-2zm0 18H5V5h14v14z")
    public val Tv: ImageVector = icon("Tv",
        "M21 3H3c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h5v2h8v-2h5c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 14H3V5h18v12z")
    public val Computer: ImageVector = icon("Computer",
        "M20 18c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2H4c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2H0v2h24v-2h-4zM4 6h16v10H4V6z")
    public val Warning: ImageVector = icon("Warning", "M1 21h22L12 2 1 21zm12-3h-2v-2h2v2zm0-4h-2v-4h2v4z")
    public val Lock: ImageVector = icon("Lock",
        "M18 8h-1V6c0-2.76-2.24-5-5-5S7 3.24 7 6v2H6c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V10c0-1.1-.9-2-2-2zm-6 9c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2zm3.1-9H8.9V6c0-1.71 1.39-3.1 3.1-3.1 1.71 0 3.1 1.39 3.1 3.1v2z")
    public val CloudOff: ImageVector = icon("CloudOff",
        "M19.35 10.04C18.67 6.59 15.64 4 12 4c-1.48 0-2.85.43-4.01 1.17l1.46 1.46C10.21 6.23 11.08 6 12 6c3.04 0 5.5 2.46 5.5 5.5v.5H19c1.66 0 3 1.34 3 3 0 1.13-.64 2.11-1.56 2.62l1.45 1.45C23.16 18.16 24 16.68 24 15c0-2.64-2.05-4.78-4.65-4.96zM3 5.27l2.75 2.74C2.56 8.15 0 10.77 0 14c0 3.31 2.69 6 6 6h11.73l2 2L21 20.73 4.27 4 3 5.27zM7.73 10l8 8H6c-2.21 0-4-1.79-4-4s1.79-4 4-4h1.73z")
    public val Logout: ImageVector = icon("Logout",
        "M17 7l-1.41 1.41L18.17 11H8v2h10.17l-2.58 2.58L17 17l5-5-5-5zM4 5h8V3H4c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h8v-2H4V5z")
    public val Tune: ImageVector = icon("Tune",
        "M3 17v2h6v-2H3zm0-12v2h10V5H3zm10 16v-2h8v-2h-8v-2h-2v6h2zM7 9v2H3v2h4v2h2V9H7zm14 4v-2H11v2h10zm-6-8v2h6V5h-6zm-2 6h2V3h-2v8z")

    /** Radio: a mast sending out waves. */
    public val Radio: ImageVector = icon("Radio",
        "M12 10c-1.1 0-2 .9-2 2 0 .74.4 1.38 1 1.73V21h2v-7.27c.6-.35 1-.99 1-1.73 0-1.1-.9-2-2-2zM7.76 7.76L6.34 6.34C4.9 7.79 4 9.79 4 12s.9 4.21 2.34 5.66l1.42-1.42C6.67 15.16 6 13.66 6 12s.67-3.16 1.76-4.24zM17.66 6.34l-1.42 1.42C17.33 8.84 18 10.34 18 12s-.67 3.16-1.76 4.24l1.42 1.42C19.1 16.21 20 14.21 20 12s-.9-4.21-2.34-5.66zM4.93 4.93L3.51 3.51C1.34 5.69 0 8.69 0 12s1.34 6.31 3.51 8.49l1.42-1.42C3.12 17.26 2 14.76 2 12s1.12-5.26 2.93-7.07zM20.49 3.51l-1.42 1.42C20.88 6.74 22 9.24 22 12s-1.12 5.26-2.93 7.07l1.42 1.42C22.66 18.31 24 15.31 24 12s-1.34-6.31-3.51-8.49z")
    /** New to you: a large star with two small ones. */
    public val Sparkles: ImageVector = icon("Sparkles",
        "M10 4l2.1 5.9L18 12l-5.9 2.1L10 20l-2.1-5.9L2 12l5.9-2.1zM19 2l.9 2.6 2.6.9-2.6.9L19 9l-.9-2.6-2.6-.9 2.6-.9zM19 15l.9 2.6 2.6.9-2.6.9L19 22l-.9-2.6-2.6-.9 2.6-.9z")
    /** What comes after everything played: an arrow in a circle. */
    public val ArrowCircle: ImageVector = icon("ArrowCircle",
        "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 18c-4.42 0-8-3.58-8-8s3.58-8 8-8 8 3.58 8 8-3.58 8-8 8zm0-9H8v2h4v3l4-4-4-4z")

    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(path), fill = SolidColor(androidx.compose.ui.graphics.Color.Black))
            .build()
}
