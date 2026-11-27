package ru.local.vkteams.mcp

import kotlin.test.Test
import kotlin.test.assertEquals

/** Expected values computed with the reference Python implementation (hmac + urllib.parse.quote(safe="")). */
class VkTeamsAuthClientTest {

    @Test
    fun `session key matches the desktop derivation`() {
        assertEquals(
            "MnDNq30p7LsiATalM9kWXDGOok04oPxb5+fkD69JRno=",
            VkTeamsAuthClient.deriveSessionKey("AB12CD", "secret-ü"),
        )
    }

    @Test
    fun `startSession signature matches the desktop algorithm`() {
        val key = VkTeamsAuthClient.deriveSessionKey("AB12CD", "secret-ü")
        val params = mapOf(
            "a" to "tok/en+x=",
            "f" to "json",
            "events" to "myInfo,presence",
            "ts" to "1700000000",
            "k" to "ic1DcTU-u6i6jrDP",
        )
        assertEquals(
            "tu0HNF2s43AZiqcBztwwFzieVCVBAovdGW2WueY7Xvc=",
            VkTeamsAuthClient.sign("POST", "https://api.example.com/api/v139/wim/aim/startSession", params, key),
        )
    }

    @Test
    fun `percent encoding reserves nothing`() {
        assertEquals("a%2Fb%20c%2B%3D~_.-%C3%BC", VkTeamsAuthClient.pct("a/b c+=~_.-ü"))
    }
}
