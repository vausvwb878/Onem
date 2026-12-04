package com.onetunnel.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.onetunnel.app.model.AppSettings
import com.onetunnel.app.model.ThemeMode
import com.onetunnel.app.model.TunnelMode
import com.onetunnel.app.model.TunnelProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private val Context.dataStore by preferencesDataStore(name = "onetunnel_prefs")

class ProfileRepository(private val context: Context) {

    private object Keys {
        val ENCRYPTED_PROFILES = stringPreferencesKey("encrypted_profiles_v1")
        val ACTIVE_PROFILE_ID = stringPreferencesKey("active_profile_id")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val FORCE_TUNNEL_DNS = booleanPreferencesKey("force_tunnel_dns")
        val BLOCK_IPV6_LEAK = booleanPreferencesKey("block_ipv6_leak")
        val MTU = intPreferencesKey("mtu")
        val LOCAL_SOCKS_PORT = intPreferencesKey("local_socks_port")
    }

    val profilesFlow: Flow<List<TunnelProfile>> = context.dataStore.data.map { prefs ->
        val encrypted = prefs[Keys.ENCRYPTED_PROFILES] ?: return@map emptyList()
        val jsonStr = KeystoreCrypto.decrypt(encrypted) ?: return@map emptyList()
        parseProfilesJson(jsonStr)
    }

    val activeProfileIdFlow: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[Keys.ACTIVE_PROFILE_ID]
    }

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            themeMode = ThemeMode.fromWireName(prefs[Keys.THEME_MODE]),
            autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: true,
            forceTunnelDns = prefs[Keys.FORCE_TUNNEL_DNS] ?: true,
            blockIpv6Leak = prefs[Keys.BLOCK_IPV6_LEAK] ?: true,
            mtu = (prefs[Keys.MTU] ?: 1500).coerceIn(1280, 1500),
            localSocksPort = (prefs[Keys.LOCAL_SOCKS_PORT] ?: 10808).coerceIn(1024, 65535)
        )
    }

    suspend fun getActiveProfile(): TunnelProfile? {
        val profiles = profilesFlow.first()
        val activeId = activeProfileIdFlow.first()
        return profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    }

    suspend fun getSettings(): AppSettings = settingsFlow.first()

    suspend fun upsertProfile(profile: TunnelProfile) {
        val current = profilesFlow.first().toMutableList()
        val idx = current.indexOfFirst { it.id == profile.id }
        if (idx >= 0) {
            current[idx] = profile
        } else {
            current.add(profile)
        }
        saveProfilesList(current, selectIfNone = profile.id)
    }

    suspend fun deleteProfile(profileId: String) {
        val current = profilesFlow.first().filterNot { it.id == profileId }
        val activeId = activeProfileIdFlow.first()
        context.dataStore.edit { prefs ->
            prefs[Keys.ENCRYPTED_PROFILES] = KeystoreCrypto.encrypt(serializeProfiles(current))
            if (activeId == profileId) {
                if (current.isNotEmpty()) {
                    prefs[Keys.ACTIVE_PROFILE_ID] = current.first().id
                } else {
                    prefs.remove(Keys.ACTIVE_PROFILE_ID)
                }
            }
        }
    }

    suspend fun duplicateProfile(profileId: String): TunnelProfile? {
        val current = profilesFlow.first()
        val source = current.firstOrNull { it.id == profileId } ?: return null
        val copy = source.copy(
            id = UUID.randomUUID().toString(),
            name = "${source.name} (Salinan)"
        )
        saveProfilesList(current + copy)
        return copy
    }

    suspend fun setActiveProfile(profileId: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ACTIVE_PROFILE_ID] = profileId
        }
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { prefs ->
            val current = AppSettings(
                themeMode = ThemeMode.fromWireName(prefs[Keys.THEME_MODE]),
                autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: true,
                forceTunnelDns = prefs[Keys.FORCE_TUNNEL_DNS] ?: true,
                blockIpv6Leak = prefs[Keys.BLOCK_IPV6_LEAK] ?: true,
                mtu = prefs[Keys.MTU] ?: 1500,
                localSocksPort = prefs[Keys.LOCAL_SOCKS_PORT] ?: 10808
            )
            val updated = transform(current)
            prefs[Keys.THEME_MODE] = updated.themeMode.wireName
            prefs[Keys.AUTO_RECONNECT] = updated.autoReconnect
            prefs[Keys.FORCE_TUNNEL_DNS] = updated.forceTunnelDns
            prefs[Keys.BLOCK_IPV6_LEAK] = updated.blockIpv6Leak
            prefs[Keys.MTU] = updated.mtu.coerceIn(1280, 1500)
            prefs[Keys.LOCAL_SOCKS_PORT] = updated.localSocksPort.coerceIn(1024, 65535)
        }
    }

    suspend fun exportProfilesJson(): String {
        val profiles = profilesFlow.first()
        return JSONObject().apply {
            put("app", "OneTunnel")
            put("version", 1)
            put("profiles", JSONArray().apply {
                profiles.forEach { put(it.toJson()) }
            })
        }.toString(2)
    }

    suspend fun importProfilesFromText(rawText: String): Int {
        val trimmed = rawText.trim()
        val imported = mutableListOf<TunnelProfile>()
        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val arr = obj.optJSONArray("profiles")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let {
                        imported.add(TunnelProfile.fromJson(it).copy(id = UUID.randomUUID().toString()))
                    }
                }
            } else {
                imported.add(TunnelProfile.fromJson(obj).copy(id = UUID.randomUUID().toString()))
            }
        } else if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let {
                    imported.add(TunnelProfile.fromJson(it).copy(id = UUID.randomUUID().toString()))
                }
            }
        }
        if (imported.isEmpty()) return 0

        val current = profilesFlow.first()
        saveProfilesList(current + imported, selectIfNone = imported.first().id)
        return imported.size
    }

    suspend fun pingProfile(profile: TunnelProfile): Long? = withContext(Dispatchers.IO) {
        val targetHost = when (profile.mode) {
            TunnelMode.SSH_PROXY_SNI -> profile.proxyHost.ifBlank { profile.host }
            else -> profile.host
        }
        val targetPort = when (profile.mode) {
            TunnelMode.SSH_PROXY_SNI -> if (profile.proxyHost.isNotBlank()) profile.proxyPort else profile.port
            else -> profile.port
        }
        if (targetHost.isBlank()) return@withContext null

        val useTls = profile.mode == TunnelMode.SSH_TLS ||
            profile.mode == TunnelMode.SSH_WSS ||
            profile.mode == TunnelMode.SSH_CF_WS ||
            profile.mode == TunnelMode.SSH_SNI_SPOOF

        val startNs = System.nanoTime()
        return@withContext runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(targetHost, targetPort), 5000)
                if (useTls) {
                    val sniHost = profile.sni.ifBlank { targetHost }
                    val sslSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(socket, sniHost, targetPort, true) as SSLSocket
                    if (sniHost.isNotBlank()) {
                        val params = SSLParameters()
                        params.serverNames = listOf(SNIHostName(sniHost))
                        sslSocket.sslParameters = params
                    }
                    sslSocket.soTimeout = 5000
                    sslSocket.startHandshake()
                }
            }
            ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        }.getOrNull()
    }

    private suspend fun saveProfilesList(list: List<TunnelProfile>, selectIfNone: String? = null) {
        val activeId = activeProfileIdFlow.first()
        context.dataStore.edit { prefs ->
            prefs[Keys.ENCRYPTED_PROFILES] = KeystoreCrypto.encrypt(serializeProfiles(list))
            if (activeId == null && selectIfNone != null) {
                prefs[Keys.ACTIVE_PROFILE_ID] = selectIfNone
            }
        }
    }

    private fun serializeProfiles(list: List<TunnelProfile>): String {
        return JSONArray().apply {
            list.forEach { put(it.toJson()) }
        }.toString()
    }

    private fun parseProfilesJson(jsonStr: String): List<TunnelProfile> {
        return runCatching {
            val arr = JSONArray(jsonStr)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(TunnelProfile.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
    }
}
