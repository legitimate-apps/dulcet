package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.fold

/**
 * Tags a ripper writes when it doesn't know the disc. They look like tags but say nothing about which
 * song a file is. The words are the ones common rippers and players use in their own languages.
 */
internal object PlaceholderTags {
    private val artists = names(
        "Unknown", "Unknown Artist", "No Artist", "Various", "Various Artists", "VA", "V.A", "V/A",
        "Unbekannt", "Unbekannter Interpret", "Unbekannter Künstler", "Verschiedene", "Verschiedene Interpreten", "Verschiedene Künstler",
        "Artiste inconnu", "Interprète inconnu", "Artistes divers", "Artistes variés", "Compilation",
        "Desconocido", "Artista desconocido", "Intérprete desconocido", "Varios", "Varios artistas",
        "Artista sconosciuto", "Artisti vari", "Autori vari", "Desconhecido", "Artista desconhecido", "Vários artistas", "Vários intérpretes",
        "Onbekend", "Onbekende artiest", "Diverse artiesten", "Okänd artist", "Blandade artister", "Ukendt kunstner", "Diverse kunstnere",
        "Ukjent artist", "Diverse artister", "Tuntematon esittäjä", "Tuntematon artisti", "Eri esittäjiä",
        "Nieznany wykonawca", "Nieznany artysta", "Różni wykonawcy", "Neznámý interpret", "Různí interpreti", "Bilinmeyen sanatçı",
        "Неизвестный исполнитель", "Неизвестен", "Разные исполнители", "不明なアーティスト", "不明", "未知艺术家", "未知藝術家", "未知艺人", "群星", "알 수 없는 아티스트",
    )
    private val albums = names(
        "Unknown", "Unknown Album", "No Album", "Unknown Disc", "Unknown Title", "Unbekannt", "Unbekanntes Album", "Unbekannter Titel", "Album inconnu",
        "Desconocido", "Álbum desconocido", "Album sconosciuto", "Desconhecido", "Álbum desconhecido", "Onbekend", "Onbekend album", "Okänt album",
        "Ukendt album", "Ukjent album", "Tuntematon albumi", "Tuntematon levy", "Nieznany album", "Neznámé album", "Bilinmeyen albüm",
        "Неизвестный альбом", "Неизвестен", "不明なアルバム", "不明", "未知专辑", "未知唱片集", "未知專輯", "알 수 없는 앨범",
    )
    private val titles = names(
        "Unknown", "Unknown Title", "Unknown Track", "Unbekannt", "Unbekannter Titel", "Titre inconnu", "Piste inconnue", "Título desconocido",
        "Titolo sconosciuto", "Título desconhecido", "Onbekende titel", "Неизвестно", "不明なタイトル", "未知标题",
    )
    private val numbered = Regex(
        "(" + names("Track", "Audio Track", "AudioTrack", "Titel", "Titre", "Piste", "Pista", "Título", "Titolo", "Traccia", "Faixa", "Nummer", "Spår", "Spor",
            "Raita", "Kappale", "Utwór", "Ścieżka", "Stopa", "Skladba", "Parça", "Дорожка", "Трек", "トラック", "曲目", "音轨", "音軌", "트랙")
            .joinToString("|", transform = Regex::escape) + ")[ _.#-]*\\d+(\\.\\w+)?",
    )
    // Players put the date of the rip after the name of an unknown album.
    private val dated = Regex("\\s*\\(\\d.*$")

    private fun names(vararg names: String): Set<String> = names.mapTo(HashSet(), ::plain)
    private fun plain(text: String): String = fold(text).trim { !it.isLetterOrDigit() }

    fun isArtist(text: String): Boolean = plain(text) in artists
    fun isAlbum(text: String): Boolean = plain(fold(text).replace(dated, "")) in albums
    fun isTitle(text: String): Boolean = plain(text) in titles
    /** "Track 10": a ripper's, but also what some songs are called. */
    fun isNumbered(title: String): Boolean = numbered.matches(plain(title))
}
