package org.aevora.agent.device

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aevora.agent.link.KeyValueStore

val Context.agentPrefs: DataStore<Preferences> by preferencesDataStore(name = "agent")

/** [KeyValueStore] over Preferences DataStore. Small values; each write is durable on return. */
class DataStoreKv(private val ds: DataStore<Preferences>) : KeyValueStore {
    private fun snapshot(): Preferences = runBlocking { ds.data.first() }

    private fun write(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        runBlocking { ds.edit { block(it) } }
    }

    override fun getString(key: String) = snapshot()[stringPreferencesKey(key)]
    override fun getLong(key: String) = snapshot()[longPreferencesKey(key)]
    override fun getBoolean(key: String) = snapshot()[booleanPreferencesKey(key)]
    override fun putString(key: String, value: String) = write { it[stringPreferencesKey(key)] = value }
    override fun putLong(key: String, value: Long) = write { it[longPreferencesKey(key)] = value }
    override fun putBoolean(key: String, value: Boolean) = write { it[booleanPreferencesKey(key)] = value }
    override fun remove(keys: Collection<String>) = write { prefs ->
        keys.forEach {
            prefs.remove(stringPreferencesKey(it))
            prefs.remove(longPreferencesKey(it))
            prefs.remove(booleanPreferencesKey(it))
        }
    }
}
