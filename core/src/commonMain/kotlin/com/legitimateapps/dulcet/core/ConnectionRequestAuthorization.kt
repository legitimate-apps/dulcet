package com.legitimateapps.dulcet.core

/** Recheck a prepared native request after asynchronous callbacks and before engine dispatch.
 * Ownership equality alone cannot authorize a transport route that has since been removed.
 */
public object ConnectionRequestAuthorization {
    private val belongs = Remembered<Pair<String, String>, String>()

    internal fun canStartDownload(anchorBaseUrl: String, username: String, routeBaseUrl: String,
        generation: Long?, attemptGeneration: Long,
    ): Boolean {
        if (!isCurrent(anchorBaseUrl, username, routeBaseUrl, generation)) return false
        if (generation == null) return true
        val selected = ConnectionRouteRegistry.leaseFor(anchorBaseUrl, username) ?: return false
        return selected.baseUrl == routeBaseUrl && selected.generation == generation &&
            selected.attemptGeneration == attemptGeneration
    }

    public fun isCurrent(anchorBaseUrl: String, username: String, routeBaseUrl: String, generation: Long?): Boolean {
        val enrolled = ConnectionRouteRegistry.isEnrolled(anchorBaseUrl, username)
        return if (generation == null) {
            !enrolled &&
                belongs.answer(anchorBaseUrl to routeBaseUrl) { (anchor, route) -> ConnectionResourcePolicy.resolve(anchor, route) } != null
        } else {
            ConnectionRouteRegistry.authorizes(anchorBaseUrl, username, routeBaseUrl, generation)
        }
    }
}
