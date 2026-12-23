package com.legitimateapps.dulcet.core

/**
 * What a mistyped name must and must not find, over one small library. The device's search
 * ([SearchTyposTest]) runs it; a server that corrects typing itself has to pass the same table.
 */
internal object SearchTypoCases {
    val artists = listOf(
        "Radiohead", "Billie Eilish", "Fleetwood Mac", "The Beatles", "Metallica", "Coldplay", "Nirvana", "Arctic Monkeys",
        "Kendrick Lamar", "Beyoncé", "Sabrina Carpenter", "Phoebe Bridgers", "Pink Floyd", "Daft Punk", "Gorillaz", "Sigur Rós",
        "Guns N' Roses", "Queen", "ABBA", "Adele", "Taylor Swift", "Björk", "John Lennon", "Alex Clare", "Sia", "Moby", "R.E.M.",
        "Lenin Choir",
    )

    /** Typed, and the artist that has to lead. */
    val finds = listOf(
        "radiohaed" to "Radiohead", // two letters swapped
        "radiohad" to "Radiohead", // one missing
        "raddiohead" to "Radiohead", // one doubled
        "radiphead" to "Radiohead", // the key beside it
        "tadiohead" to "Radiohead", // the first letter
        "rdaiohaed" to "Radiohead", // two mistakes in a long word
        "radiohae" to "Radiohead", // still typing
        "bilie eilish" to "Billie Eilish",
        "billie eillish" to "Billie Eilish",
        "bilie eil" to "Billie Eilish", // still typing the second word
        "fleetwod mac" to "Fleetwood Mac",
        "beetles" to "The Beatles",
        "metalica" to "Metallica",
        "coldpaly" to "Coldplay",
        "nirvanna" to "Nirvana",
        "artic monkeys" to "Arctic Monkeys",
        "kendrik lamar" to "Kendrick Lamar",
        "beyonse" to "Beyoncé",
        "sabrina carpentar" to "Sabrina Carpenter",
        "pheobe bridgers" to "Phoebe Bridgers",
        "pink flyod" to "Pink Floyd",
        "daft pank" to "Daft Punk",
        "gorilaz" to "Gorillaz",
        "guns n rosse" to "Guns N' Roses",
        "queeen" to "Queen",
        "abab" to "ABBA",
        "adelle" to "Adele",
        "taylr swift" to "Taylor Swift",
        "alex clrae" to "Alex Clare",
        "john lenin" to "John Lennon", // two known words that name nothing together
    )

    /** Too short, or too far from every name. */
    val findsNothing = listOf("sai", "rme", "mboyy", "rxdxohxad", "coldwave", "zzzz", "quuuuen", "xx")

    /** Typed right: exactly these artists, no guesses beside them. */
    val exact = listOf(
        "queen" to listOf("Queen"), "sia" to listOf("Sia"), "björk" to listOf("Björk"), "rem" to listOf("R.E.M."),
        "guns n' roses" to listOf("Guns N' Roses"), "adel" to listOf("Adele"),
    )
}
