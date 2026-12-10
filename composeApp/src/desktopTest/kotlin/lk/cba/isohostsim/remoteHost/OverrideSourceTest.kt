package lk.cba.isohostsim.remoteHost

import kotlinx.serialization.json.Json
import lk.cba.isohostsim.domain.service.remoteHost.RemoteOverride
import lk.cba.isohostsim.domain.service.remoteHost.byAgent
import lk.cba.isohostsim.domain.service.remoteHost.setByLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverrideSourceTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test fun `an override set through MCP is marked as the agent's`() {
        // As the host sends it in GET /api/overrides.
        val o = json.decodeFromString<RemoteOverride>(
            """{"id":"1","tid":"80503875","kind":"general","responseCode":"05","setBy":"MCP: qa-bot","source":"mcp",
               "createdAt":"2026-12-09T04:42:47.061Z","expiresAt":"2026-12-09T04:44:47.061Z"}""",
        )
        assertTrue(o.byAgent)
        assertEquals("qa-bot via MCP", o.setByLabel)
    }

    @Test fun `a tester's override is shown as before`() {
        val o = json.decodeFromString<RemoteOverride>(
            """{"id":"2","tid":"80503875","noResponse":true,"setBy":"Gimhan","createdAt":"2026-12-09T04:42:47.061Z"}""",
        )
        assertFalse(o.byAgent)
        assertEquals("Gimhan", o.setByLabel)
        assertNull(o.copy(setBy = null).setByLabel)
    }

    @Test fun `an agent override without a name still reads clearly`() {
        val o = RemoteOverride(id = "3", tid = "1", setBy = "MCP:", source = "mcp", createdAt = "2026-12-09T04:42:47Z")
        assertEquals("agent via MCP", o.setByLabel)
    }
}

class OverrideFaultFieldsTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test fun `reads targeted, counted fault overrides as the host sends them`() {
        val o = json.decodeFromString<RemoteOverride>(
            """{"id":"4","tid":"56160471","kind":"general","match":{"mti":"0200","processingCode":"000000"},"count":2,
               "dropConnection":true,"corruptReply":"stan","issuerAuthData":"corrupt","source":"mcp","setBy":"MCP: bot",
               "createdAt":"2026-12-10T04:00:00Z","expiresAt":"2026-12-10T04:30:00Z"}""",
        )
        assertEquals("0200", o.match?.mti)
        assertEquals("000000", o.match?.processingCode)
        assertEquals(2, o.count)
        assertEquals(true, o.dropConnection)
        assertEquals("stan", o.corruptReply)
        assertEquals("corrupt", o.issuerAuthData)
    }
}
