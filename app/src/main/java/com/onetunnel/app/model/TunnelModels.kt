package com.onetunnel.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class TunnelMode(
    val wireName: String,
    val displayName: String,
    val defaultPort: Int
) {
    SSH_TLS("ssh_tls", "SSH TLS Tunnel", 443),
    SSH_PROXY_SNI("ssh_proxy_sni", "SSH + Proxy + SNI", 22),
    SSH_SNI_SPOOF("ssh_sni_spoof", "SSH + SNI Spoofing", 443),
    SSH_WS("ssh_ws", "SSH WS (Plain)", 80),
    SSH_WSS("ssh_wss", "SSH WSS (TLS)", 443),
    SSH_CF_WS("ssh_cf_ws", "SSH + SNI Cloudflare", 443);

    companion object {
        fun fromWireName(value: String?): TunnelMode {
            return entries.firstOrNull { it.wireName == value } ?: SSH_TLS
        }
    }
}

enum class AuthType(val wireName: String) {
    PASSWORD("password"),
    PRIVATE_KEY("private_key");

    companion object {
        fun fromWireName(value: String?): AuthType {
            return entries.firstOrNull { it.wireName == value } ?: PASSWORD
        }
    }
}

enum class PerAppMode(val wireName: String, val displayName: String) {
    ALL("all", "Semua Aplikasi"),
    INCLUDE("include", "Hanya Aplikasi Dipilih"),
    EXCLUDE("exclude", "Kecualikan Aplikasi Dipilih");

    companion object {
        fun fromWireName(value: String?): PerAppMode {
            return entries.firstOrNull { it.wireName == value } ?: ALL
        }
    }
}

enum class ThemeMode(val wireName: String) {
    DARK_NAVY("dark_navy"),
    LIGHT_CLASSIC("light_classic"),
    SYSTEM("system");

    companion object {
        fun fromWireName(value: String?): ThemeMode {
            return entries.firstOrNull { it.wireName == value } ?: DARK_NAVY
        }
    }
}

data class TunnelProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val mode: TunnelMode = TunnelMode.SSH_TLS,
    val host: String = "",
    val port: Int = 443,
    val username: String = "",
    val authType: AuthType = AuthType.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val keyPassphrase: String = "",
    val sni: String = "",
    val payloadOrHost: String = "",
    val wsPath: String = "/ssh",
    val customHeaders: String = "",
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val udpgwPort: Int = 7300,
    val dnsServer: String = "1.1.1.1",
    val secondaryDns: String = "8.8.8.8",
    val keepaliveIntervalSec: Int = 25,
    val compressionEnabled: Boolean = false,
    val perAppMode: PerAppMode = PerAppMode.ALL,
    val perAppPackages: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("mode", mode.wireName)
        put("host", host)
        put("port", port)
        put("username", username)
        put("authType", authType.wireName)
        put("password", password)
        put("privateKey", privateKey)
        put("keyPassphrase", keyPassphrase)
        put("sni", sni)
        put("payloadOrHost", payloadOrHost)
        put("wsPath", wsPath)
        put("customHeaders", customHeaders)
        put("proxyHost", proxyHost)
        put("proxyPort", proxyPort)
        put("udpgwPort", udpgwPort)
        put("dnsServer", dnsServer)
        put("secondaryDns", secondaryDns)
        put("keepaliveIntervalSec", keepaliveIntervalSec)
        put("compressionEnabled", compressionEnabled)
        put("perAppMode", perAppMode.wireName)
        put("perAppPackages", JSONArray(perAppPackages))
    }

    fun toNativeConfigJson(settings: AppSettings): String {
        return toJson().apply {
            put("localSocksPort", settings.localSocksPort)
            put("mtu", settings.mtu)
            put("forceTunnelDns", settings.forceTunnelDns)
            put("blockIpv6Leak", settings.blockIpv6Leak)
        }.toString()
    }

    fun endpointSummary(): String {
        return when (mode) {
            TunnelMode.SSH_PROXY_SNI -> {
                val proxy = if (proxyHost.isNotBlank()) " via $proxyHost:$proxyPort" else ""
                "$host:$port$proxy"
            }
            TunnelMode.SSH_CF_WS, TunnelMode.SSH_WSS, TunnelMode.SSH_SNI_SPOOF -> {
                val sniText = if (sni.isNotBlank()) " • SNI: $sni" else ""
                "$host:$port$sniText"
            }
            TunnelMode.SSH_WS -> "$host:$port ($wsPath)"
            TunnelMode.SSH_TLS -> {
                val sniText = if (sni.isNotBlank()) " • SNI: $sni" else ""
                "$host:$port$sniText"
            }
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): TunnelProfile {
            val pkgs = mutableListOf<String>()
            val arr = obj.optJSONArray("perAppPackages")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (pkg.isNotBlank()) pkgs.add(pkg)
                }
            }
            return TunnelProfile(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = obj.optString("name"),
                mode = TunnelMode.fromWireName(obj.optString("mode")),
                host = obj.optString("host"),
                port = obj.optInt("port", 443).coerceIn(1, 65535),
                username = obj.optString("username"),
                authType = AuthType.fromWireName(obj.optString("authType")),
                password = obj.optString("password"),
                privateKey = obj.optString("privateKey"),
                keyPassphrase = obj.optString("keyPassphrase"),
                sni = obj.optString("sni"),
                payloadOrHost = obj.optString("payloadOrHost"),
                wsPath = obj.optString("wsPath").ifBlank { "/ssh" },
                customHeaders = obj.optString("customHeaders"),
                proxyHost = obj.optString("proxyHost"),
                proxyPort = obj.optInt("proxyPort", 8080).coerceIn(1, 65535),
                udpgwPort = obj.optInt("udpgwPort", 7300).coerceIn(1, 65535),
                dnsServer = obj.optString("dnsServer").ifBlank { "1.1.1.1" },
                secondaryDns = obj.optString("secondaryDns").ifBlank { "8.8.8.8" },
                keepaliveIntervalSec = obj.optInt("keepaliveIntervalSec", 25).coerceIn(0, 300),
                compressionEnabled = obj.optBoolean("compressionEnabled", false),
                perAppMode = PerAppMode.fromWireName(obj.optString("perAppMode")),
                perAppPackages = pkgs
            )
        }
    }
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.DARK_NAVY,
    val autoReconnect: Boolean = true,
    val forceTunnelDns: Boolean = true,
    val blockIpv6Leak: Boolean = true,
    val mtu: Int = 1500,
    val localSocksPort: Int = 10808
)

sealed class TunnelStatus {
    data object Disconnected : TunnelStatus()
    data class Connecting(val profileName: String) : TunnelStatus()
    data class Reconnecting(val profileName: String, val reason: String) : TunnelStatus()
    data class Connected(val profileName: String, val connectedAtMs: Long) : TunnelStatus()
    data class Error(val message: String) : TunnelStatus()
}

data class TrafficStats(
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val rxBytesPerSec: Long = 0L
)

enum class LogLevel(val code: Int, val label: String) {
    DEBUG(0, "DBG"),
    INFO(1, "INF"),
    WARN(2, "WRN"),
    ERROR(3, "ERR");

    companion object {
        fun fromCode(code: Int): LogLevel = entries.firstOrNull { it.code == code } ?: INFO
    }
}

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val tag: String,
    val message: String
)
