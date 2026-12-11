package lk.cba.isohostsim.remoteHost

import kotlinx.serialization.json.Json
import lk.cba.isohostsim.domain.service.remoteHost.ClaimsPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaimsTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test fun `reads the claims list as the host sends it`() {
        // GET /api/claims on host_sim_backend_node.
        val page = json.decodeFromString<ClaimsPage>(
            """{"items":[{"id":"c1","tid":"56160471","owner":"gimhan","claimedAt":"2026-12-11T06:38:00.000Z",
               "lastUsedAt":"2026-12-11T09:02:00.000Z","expiresAt":"2026-12-11T17:02:00.000Z","extra":1}],
               "limits":{"idleHours":8,"maxHours":24}}""",
        )
        val c = page.items.single()
        assertEquals("56160471", c.tid)
        assertEquals("gimhan", c.owner)
        assertEquals("2026-12-11T17:02:00.000Z", c.expiresAt)
        assertEquals(8, page.limits?.idleHours)
        assertEquals(24, page.limits?.maxHours)
    }

    @Test fun `an empty list without limits still reads`() {
        val page = json.decodeFromString<ClaimsPage>("""{"items":[]}""")
        assertTrue(page.items.isEmpty())
        assertNull(page.limits)
    }
}
