package com.legitimateapps.dulcet.core

/** Pure account-scoped gate; product identity cannot grant an extension. */
internal object DiscoverCapabilityResolver {
    fun resolve(extensions: Map<String, Set<Int>>?, catalogAllowed: Boolean): DiscoverFeatureAccess =
        resolve(extensions, catalogAllowed, null)

    /**
     * A failed redetection retains metadata, but does not authorize new requests. It also retains
     * whether a wish may be added or removed: that only saves it on the device, and [WishOutbox]
     * sends it after a known answer. [catalogAllowed] is false once access was refused: Dulcet Server
     * answers this read without sign-in, so a 401 or 403 comes from something in front of it.
     */
    fun resolve(extensions: Map<String, Set<Int>>?, catalogAllowed: Boolean, previous: DiscoverFeatureAccess?): DiscoverFeatureAccess {
        val known = extensions != null
        val discover = extensions?.get("dulcetDiscover")?.contains(1) ?: previous?.discoverAvailable ?: false
        val wishlist = extensions?.get("dulcetWishlist")?.contains(1) ?: previous?.wishlistAvailable ?: false
        val requests = extensions?.get("dulcetRequests")?.contains(1) ?: previous?.requestsAvailable ?: false
        val allowed = known && catalogAllowed
        val mayAdd = catalogAllowed && if (known) discover && wishlist else previous?.canAddWish == true
        val mayRemove = catalogAllowed && if (known) wishlist else previous?.canRemoveWish == true
        return DiscoverFeatureAccess(if (known) "known" else "unresolved",
            if (known) null else DiscoverFailure("invalid-response", null, true), discover, wishlist,
            allowed && discover, allowed && wishlist, mayAdd,
            mayRemove, allowed && (discover || wishlist), requests && discover && wishlist)
    }
}
