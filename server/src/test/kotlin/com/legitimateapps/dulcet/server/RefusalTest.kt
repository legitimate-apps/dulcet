package com.legitimateapps.dulcet.server

import kotlin.test.*

class RefusalTest {
    @Test fun theExamplesPasswordIsRefusedAndAnyOtherIsNot() {
        for (example in listOf("change me", "change-me", "Change Me ")) assertNotNull(refusal(mapOf("DULCET_ADMIN_PASSWORD" to example)))
        for (own in listOf("change me now", "a", "")) assertNull(refusal(mapOf("DULCET_ADMIN_PASSWORD" to own)))
        assertNull(refusal(emptyMap()))
    }
}
