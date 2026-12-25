package com.legitimateapps.dulcet.core

/** Recheck a prepared native request after asynchronous callbacks and before engine dispatch.
 * Ownership equality alone cannot authorize a transport route that has since been removed.
 */
public object ConnectionRequestAuthorization {
    private val belongs = Remembered<Pair<String, String>, String>()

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
