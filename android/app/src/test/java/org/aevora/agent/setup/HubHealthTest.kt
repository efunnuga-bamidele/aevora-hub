package org.aevora.agent.setup

import org.junit.Assert.assertEquals
import org.junit.Test

class HubHealthTest {
    @Test
    fun upAnswer() {
        val body = """{"version":"0.1.0","uptime_s":125,"off":false,"devices_online":1,"devices_total":2}"""
        assertEquals(HubHealth.Up("0.1.0", 125, off = false, devicesOnline = 1, devicesTotal = 2), HubHealth.parse(200, body))
    }

    @Test
    fun switchedOffAnswer() {
        val body = """{"version":"0.2.0","uptime_s":5,"off":true,"devices_online":0,"devices_total":0}"""
        assertEquals(HubHealth.Up("0.2.0", 5, off = true, devicesOnline = 0, devicesTotal = 0), HubHealth.parse(200, body))
    }

    @Test
    fun downAnswers() {
        assertEquals(HubHealth.Down("answered HTTP 404"), HubHealth.parse(404, "Not Found"))
        assertEquals(HubHealth.Down("answered HTTP 400"), HubHealth.parse(400, "Invalid host header"))
        for (body in listOf(
            null, "", "<html>", "[]", "{}",
            """{"version":"0.1.0","uptime_s":1,"off":"false","devices_online":0,"devices_total":0}""",
            """{"version":1,"uptime_s":1,"off":false,"devices_online":0,"devices_total":0}""",
            """{"version":"0.1.0","uptime_s":1,"off":false,"devices_online":0}""",
        )) {
            assertEquals(body, HubHealth.Down(HubHealth.UNEXPECTED), HubHealth.parse(200, body))
        }
    }

    @Test
    fun urlIsTheLoopbackAdminPort() {
        assertEquals("http://127.0.0.1:8712/health", HubHealth.URL)
    }
}
