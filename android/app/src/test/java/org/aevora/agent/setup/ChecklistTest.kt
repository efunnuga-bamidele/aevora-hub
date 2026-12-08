package org.aevora.agent.setup

import java.io.File
import org.aevora.agent.link.AgentStore
import org.aevora.agent.link.LinkState
import org.aevora.agent.link.MemoryKv
import org.aevora.agent.link.NotificationAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecklistTest {
    private val allApps = SETUP_APPS.map { it.packageName }.toSet()

    private val good = SetupFacts(
        hostsHub = true, installed = allApps, notificationAccess = NotificationAccess.ON, accessibility = true, screenLockSecure = true,
        batteryUnrestricted = true, picklistSeen = true, pairedAs = "tablet", link = LinkState.CONNECTED, agentOff = false,
        runCommandGranted = true, hub = HubHealth.Up("0.1.0", 7500, off = false, devicesOnline = 2, devicesTotal = 3),
    )

    private fun rows(f: SetupFacts) = checklist(f).flatMap { it.rows }.associateBy { it.id }

    @Test
    fun everythingInPlaceIsAllGreenWithNoButtons() {
        val all = rows(good)
        all.values.forEach {
            assertEquals(it.id, Light.GREEN, it.light)
            if (it.id != "picklist") assertNull(it.id, it.fix) // Review stays available once reviewed
        }
        assertEquals("Up 2 h 5 min, version 0.1.0, 2 of 3 devices online", all.getValue("hub").reason)
        assertEquals("Paired as tablet", all.getValue("paired").reason)
    }

    @Test
    fun hubHostShowsTermuxAppsAndOtherDevicesShowTailscale() {
        val host = rows(good).keys
        assertTrue(host.containsAll(listOf("termux", "termux_boot", "termux_api", "tailsocks", "chatgpt", "run_command", "hub")))
        assertFalse("tailscale" in host)
        val other = rows(good.copy(hostsHub = false)).keys
        assertTrue(other.containsAll(listOf("tailscale", "chatgpt")))
        listOf("termux", "termux_boot", "termux_api", "tailsocks", "run_command", "hub").forEach { assertFalse(it, it in other) }
    }

    @Test
    fun missingAppsAreRedOrAmberWithTheirStorePage() {
        val r = rows(good.copy(installed = emptySet()))
        for (id in listOf("termux", "termux_boot", "tailsocks")) {
            assertEquals(id, Light.RED, r.getValue(id).light)
            assertEquals("Not installed", r.getValue(id).reason)
        }
        for (id in listOf("termux_api", "chatgpt")) {
            assertEquals(id, Light.AMBER, r.getValue(id).light)
            assertEquals("Not installed (optional)", r.getValue(id).reason)
        }
        assertEquals(Fix.OpenStore("https://f-droid.org/packages/com.termux/"), r.getValue("termux").fix)
        assertEquals(Fix.OpenStore("https://f-droid.org/packages/io.github.bropines.tailscaled/"), r.getValue("tailsocks").fix)
        assertEquals(Fix.OpenStore("https://play.google.com/store/apps/details?id=com.openai.chatgpt"), r.getValue("chatgpt").fix)
        val tailscale = rows(good.copy(hostsHub = false, installed = emptySet())).getValue("tailscale")
        assertEquals(Light.RED, tailscale.light)
        assertEquals(Fix.OpenStore("https://play.google.com/store/apps/details?id=com.tailscale.ipn"), tailscale.fix)
    }

    @Test
    fun thisAppRowsEachStateHasItsLightReasonAndFix() {
        val r = rows(
            good.copy(notificationAccess = NotificationAccess.OFF, accessibility = false, screenLockSecure = false, batteryUnrestricted = false, picklistSeen = false),
        )
        fun check(id: String, light: Light, reason: String, fix: Fix) {
            val row = r.getValue(id)
            assertEquals(id, light, row.light)
            assertEquals(id, reason, row.reason)
            assertEquals(id, fix, row.fix)
        }
        check("notifications", Light.RED, "Off: the Hub cannot list your notifications", Fix.NotificationAccess)
        check("accessibility", Light.RED, "Off: the Hub cannot read the screen, open apps, tap or type", Fix.Accessibility)
        check("screen_lock", Light.RED, "No PIN, pattern or password: approval cards need one", Fix.ScreenLock)
        check("battery", Light.AMBER, "Optimised: Android may pause the link", Fix.BatterySettings)
        check("picklist", Light.AMBER, "Not reviewed yet", Fix.Picklist)
    }

    @Test
    fun pairingAndLinkStates() {
        val unpaired = rows(good.copy(pairedAs = null, link = LinkState.STOPPED))
        assertEquals(Light.RED, unpaired.getValue("paired").light)
        assertEquals(Fix.MainScreen, unpaired.getValue("paired").fix)
        assertEquals(CheckRow("link", "Link to the Hub", Light.RED, "Pair first"), unpaired.getValue("link"))

        val off = linkRow(good.copy(agentOff = true, link = LinkState.STOPPED))
        assertEquals(Light.AMBER to "The agent is off (kill switch)", off.light to off.reason)
        assertEquals(Fix.MainScreen, off.fix)

        val stopped = linkRow(good.copy(link = LinkState.STOPPED))
        assertEquals(Light.RED to "Not running", stopped.light to stopped.reason)
        for (state in listOf(LinkState.CONNECTING, LinkState.RECONNECTING)) {
            val row = linkRow(good.copy(link = state))
            assertEquals(Light.AMBER to "Connecting", row.light to row.reason)
            assertNull(row.fix)
        }
    }

    @Test
    fun hubRowsEachState() {
        val noTermux = hubRows(good.copy(installed = emptySet(), hub = HubHealth.Down("not answering")))
        assertEquals(CheckRow("run_command", "Termux commands", Light.RED, "Install Termux first"), noTermux[0])
        assertNull("no Termux, no Start button", noTermux[1].fix)

        val noPermission = hubRows(good.copy(runCommandGranted = false, hub = HubHealth.Down("not answering")))
        assertEquals(Light.RED, noPermission[0].light)
        assertEquals(Fix.RunCommandPermission, noPermission[0].fix)
        assertNull("not allowed yet, no Start button", noPermission[1].fix)

        val down = hubRows(good.copy(hub = HubHealth.Down("not answering")))[1]
        assertEquals(Light.RED, down.light)
        assertEquals("Not answering on 127.0.0.1:8712 (not answering)", down.reason)
        assertEquals(Fix.Hub(HubAction.START), down.fix)

        val off = hubRows(good.copy(hub = HubHealth.Up("0.1.0", 59, off = true, devicesOnline = 0, devicesTotal = 1)))[1]
        assertEquals(Light.AMBER, off.light)
        assertEquals("Switched off (up 59 s, version 0.1.0, 0 of 1 devices online)", off.reason)
        assertEquals(Fix.Hub(HubAction.STATUS), off.fix)

        val checking = hubRows(good.copy(hub = null))[1]
        assertEquals(Light.AMBER to "Checking...", checking.light to checking.reason)
    }

    @Test
    fun uptimeWords() {
        assertEquals("0 s", formatUptime(0))
        assertEquals("59 s", formatUptime(59))
        assertEquals("12 min", formatUptime(12 * 60 + 5))
        assertEquals("2 h 5 min", formatUptime(7500))
        assertEquals("3 d 4 h", formatUptime(3 * 86_400 + 4 * 3600 + 100))
    }

    @Test
    fun storeKeepsTheHubHostSwitchAndChecklistSeen() {
        val store = AgentStore(MemoryKv())
        assertFalse(store.hostsHub)
        assertFalse(store.checklistSeen)
        store.hostsHub = true
        store.checklistSeen = true
        assertTrue(store.hostsHub)
        assertTrue(store.checklistSeen)
    }

    /** Installed-app checks go through `<queries>` entries; the app can never install anything itself. */
    @Test
    fun manifestQueriesEachCheckedAppAndHasNoInstallPermission() {
        val manifest = listOf("src/main/AndroidManifest.xml", "android/app/src/main/AndroidManifest.xml")
            .map(::File).firstOrNull { it.isFile } ?: error("AndroidManifest.xml not found")
        val text = manifest.readText()
        SETUP_APPS.forEach { assertTrue(it.packageName, text.contains("<package android:name=\"${it.packageName}\" />")) }
        assertTrue(text.contains("<uses-permission android:name=\"com.termux.permission.RUN_COMMAND\" />"))
        for (forbidden in listOf("REQUEST_INSTALL_PACKAGES", "QUERY_ALL_PACKAGES", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")) {
            assertFalse(forbidden, text.contains("android:name=\"android.permission.$forbidden\""))
        }
    }
}
