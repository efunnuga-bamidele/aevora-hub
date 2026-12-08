package org.aevora.agent

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import org.aevora.agent.device.DataStoreKv
import org.aevora.agent.device.DeviceKey
import org.aevora.agent.device.DeviceKeys
import org.aevora.agent.device.agentPrefs
import org.aevora.agent.guardian.Guardian
import org.aevora.agent.link.AgentStore
import org.aevora.agent.link.Clock
import org.aevora.agent.link.LinkState
import org.aevora.agent.link.Pairing
import org.aevora.agent.link.SchemaRules

/** Process-wide singletons. The Keystore and DataStore are touched lazily, off the main thread. */
class AgentApplication : Application() {
    val kv by lazy { DataStoreKv(agentPrefs) }
    val store by lazy { AgentStore(kv) }
    val deviceKey: DeviceKey by lazy { DeviceKeys.load(kv) }
    val guardian by lazy { Guardian(asset("taxonomy.json")) }
    val pairing by lazy { Pairing(SchemaRules(asset("schema.json")), Clock.SYSTEM) }
    val appVersion: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" }

    /** The running link's state, for the screen and the tile. */
    val linkState = MutableStateFlow(LinkState.STOPPED)

    private fun asset(name: String) = assets.open(name).use { it.readBytes().toString(Charsets.UTF_8) }
}
