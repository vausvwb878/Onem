package com.onetunnel.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.onetunnel.app.OneTunnelApp
import com.onetunnel.app.R
import com.onetunnel.app.data.TunnelStateRepository
import com.onetunnel.app.model.AppSettings
import com.onetunnel.app.model.LogLevel
import com.onetunnel.app.model.PerAppMode
import com.onetunnel.app.model.TunnelProfile
import com.onetunnel.app.model.TunnelStatus
import com.onetunnel.app.nativebridge.NativeTunnelBridge
import com.onetunnel.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ServiceVpn : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var timerJob: Job? = null
    private var reconnectJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var currentProfile: TunnelProfile? = null

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    @Volatile
    private var connectedAtMs: Long = 0L

    @Volatile
    private var lastUnderlyingNetwork: Network? = null

    @Volatile
    private var isStopping: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_DISCONNECT) {
            TunnelStateRepository.appendLog(LogLevel.INFO, TAG, "Disconnect diminta oleh pengguna")
            stopTunnelAndService()
            return START_NOT_STICKY
        }

        val profileId = intent?.getStringExtra(EXTRA_PROFILE_ID)
        isStopping = false
        startForegroundNotification(
            title = getString(R.string.app_name),
            content = getString(R.string.status_connecting)
        )

        serviceScope.launch {
            val repo = (application as OneTunnelApp).profileRepository
            val settings = repo.getSettings()
            currentSettings = settings
            val profile = if (!profileId.isNullOrBlank()) {
                val active = repo.getActiveProfile()
                if (active?.id == profileId) active else {
                    repo.setActiveProfile(profileId)
                    repo.getActiveProfile()
                }
            } else {
                // Handles START_STICKY restart & Always-on VPN (SERVICE_INTERFACE)
                repo.getActiveProfile()
            }

            if (profile == null) {
                val msg = getString(R.string.no_profile_selected)
                TunnelStateRepository.appendLog(LogLevel.ERROR, TAG, msg)
                TunnelStateRepository.updateStatus(TunnelStatus.Error(msg))
                stopTunnelAndService(keepError = true)
                return@launch
            }

            currentProfile = profile
            startTunnelPipeline(profile, settings, isReconnect = action == ACTION_RECONNECT)
        }

        return START_STICKY
    }

    private suspend fun startTunnelPipeline(
        profile: TunnelProfile,
        settings: AppSettings,
        isReconnect: Boolean
    ) {
        if (isStopping) return

        val displayName = profile.name.ifBlank { profile.host }
        if (isReconnect) {
            TunnelStateRepository.updateStatus(
                TunnelStatus.Reconnecting(displayName, "Jaringan berubah")
            )
        } else {
            TunnelStateRepository.updateStatus(TunnelStatus.Connecting(displayName))
        }

        if (!NativeTunnelBridge.ensureLoaded()) {
            val err = NativeTunnelBridge.loadError ?: "Native core libonetunnel_core.so tidak ditemukan"
            TunnelStateRepository.appendLog(LogLevel.ERROR, TAG, err)
            TunnelStateRepository.updateStatus(TunnelStatus.Error(err))
            stopTunnelAndService(keepError = true)
            return
        }

        // Teardown any existing native instance before creating new TUN interface
        runCatching { NativeTunnelBridge.nativeStopTunnel() }
        closeTunInterface()

        val pfd = buildAndEstablishVpn(profile, settings)
        if (pfd == null) {
            val err = "Gagal membuat interface TUN (VpnService.establish() null)"
            TunnelStateRepository.appendLog(LogLevel.ERROR, TAG, err)
            TunnelStateRepository.updateStatus(TunnelStatus.Error(err))
            stopTunnelAndService(keepError = true)
            return
        }
        tunInterface = pfd

        val protectCallback = object : NativeTunnelBridge.ProtectCallback {
            override fun protectSocket(fd: Int): Boolean {
                return protect(fd)
            }
        }

        val eventCallback = object : NativeTunnelBridge.TunnelEventCallback {
            override fun onNativeLog(level: Int, tag: String, message: String) {
                TunnelStateRepository.appendLog(LogLevel.fromCode(level), tag, message)
            }

            override fun onStatsUpdate(txBytes: Long, rxBytes: Long) {
                TunnelStateRepository.updateStats(txBytes, rxBytes)
            }

            override fun onTunnelStopped(reason: String?) {
                if (!isStopping && !reason.isNullOrBlank()) {
                    TunnelStateRepository.appendLog(LogLevel.ERROR, "RustCore", "Tunnel berhenti: $reason")
                    TunnelStateRepository.updateStatus(TunnelStatus.Error(reason))
                    stopTunnelAndService(keepError = true)
                }
            }
        }

        val configJson = profile.toNativeConfigJson(settings)
        TunnelStateRepository.appendLog(
            LogLevel.INFO,
            TAG,
            "Memulai ${profile.mode.displayName} → ${profile.endpointSummary()}"
        )

        val rc = NativeTunnelBridge.nativeStartTunnel(
            tunFd = pfd.fd,
            configJson = configJson,
            protectCallback = protectCallback,
            eventCallback = eventCallback
        )

        if (rc != 0) {
            val err = "Rust core gagal memulai tunnel (kode $rc). Periksa Log."
            TunnelStateRepository.appendLog(LogLevel.ERROR, TAG, err)
            TunnelStateRepository.updateStatus(TunnelStatus.Error(err))
            stopTunnelAndService(keepError = true)
            return
        }

        connectedAtMs = System.currentTimeMillis()
        TunnelStateRepository.updateStatus(TunnelStatus.Connected(displayName, connectedAtMs))
        TunnelStateRepository.appendLog(LogLevel.INFO, TAG, "VPN aktif • Seluruh trafik dirutekan ke tunnel")

        if (settings.autoReconnect) {
            registerNetworkCallback()
        }
        startNotificationUpdater(displayName)
        requestTileRefresh()
    }

    private fun buildAndEstablishVpn(
        profile: TunnelProfile,
        settings: AppSettings
    ): ParcelFileDescriptor? {
        return runCatching {
            val builder = Builder()
                .setSession("One Tunnel • ${profile.name.ifBlank { profile.host }}")
                .setMtu(settings.mtu.coerceIn(1280, 1500))
                .setBlocking(false)
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)

            if (settings.blockIpv6Leak) {
                builder.addAddress("fd00:1::2", 128)
                builder.addRoute("::", 0)
            }

            val dns1 = profile.dnsServer.trim().ifBlank { "1.1.1.1" }
            val dns2 = profile.secondaryDns.trim()
            runCatching { builder.addDnsServer(dns1) }
            if (dns2.isNotBlank() && dns2 != dns1) {
                runCatching { builder.addDnsServer(dns2) }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            when (profile.perAppMode) {
                PerAppMode.ALL -> {
                    runCatching { builder.addDisallowedApplication(packageName) }
                }
                PerAppMode.INCLUDE -> {
                    val allowed = profile.perAppPackages.filter { it != packageName }
                    if (allowed.isEmpty()) {
                        runCatching { builder.addDisallowedApplication(packageName) }
                    } else {
                        allowed.forEach { pkg ->
                            runCatching { builder.addAllowedApplication(pkg) }
                        }
                    }
                }
                PerAppMode.EXCLUDE -> {
                    runCatching { builder.addDisallowedApplication(packageName) }
                    profile.perAppPackages.forEach { pkg ->
                        if (pkg != packageName) {
                            runCatching { builder.addDisallowedApplication(pkg) }
                        }
                    }
                }
            }

            builder.establish()
        }.onFailure { err ->
            TunnelStateRepository.appendLog(LogLevel.ERROR, TAG, "Builder VPN gagal: ${err.message}")
        }.getOrNull()
    }

    private fun registerNetworkCallback() {
        unregisterNetworkCallback()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        lastUnderlyingNetwork = cm.activeNetwork
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = lastUnderlyingNetwork
                lastUnderlyingNetwork = network
                if (previous != null && previous != network && !isStopping) {
                    val profile = currentProfile ?: return
                    if (!currentSettings.autoReconnect) return
                    TunnelStateRepository.appendLog(
                        LogLevel.WARN,
                        TAG,
                        "Perubahan jaringan terdeteksi — menjadwalkan reconnect otomatis"
                    )
                    reconnectJob?.cancel()
                    reconnectJob = serviceScope.launch {
                        delay(700L)
                        if (!isStopping) {
                            startTunnelPipeline(profile, currentSettings, isReconnect = true)
                        }
                    }
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
    }

    private fun unregisterNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback?.let { cb ->
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun startNotificationUpdater(profileName: String) {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive && !isStopping) {
                val stats = TunnelStateRepository.stats.value
                val elapsed = ((System.currentTimeMillis() - connectedAtMs) / 1000L).coerceAtLeast(0L)
                val summary = "↑ ${formatRate(stats.txBytesPerSec)} • ↓ ${formatRate(stats.rxBytesPerSec)} • ${formatDuration(elapsed)}"
                updateNotification("$profileName • Terhubung", summary)
                delay(1000L)
            }
        }
    }

    private fun stopTunnelAndService(keepError: Boolean = false) {
        if (isStopping) return
        isStopping = true
        timerJob?.cancel()
        reconnectJob?.cancel()
        unregisterNetworkCallback()

        runCatching {
            if (NativeTunnelBridge.isLoaded) {
                NativeTunnelBridge.nativeStopTunnel()
            }
        }
        closeTunInterface()

        if (!keepError) {
            TunnelStateRepository.updateStatus(TunnelStatus.Disconnected)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        requestTileRefresh()
    }

    private fun closeTunInterface() {
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    override fun onRevoke() {
        TunnelStateRepository.appendLog(LogLevel.WARN, TAG, "Izin VPN dicabut oleh sistem")
        stopTunnelAndService()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnelAndService(keepError = TunnelStateRepository.status.value is TunnelStatus.Error)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, ServiceVpn::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_vpn)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_disconnect, getString(R.string.notif_disconnect), disconnectIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun startForegroundNotification(title: String, content: String) {
        val notif = buildNotification(title, content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(title: String, content: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIF_ID, buildNotification(title, content))
    }

    private fun requestTileRefresh() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                TileService.requestListeningState(
                    this,
                    ComponentName(this, OneTunnelTileService::class.java)
                )
            }
        }
    }

    private fun formatRate(bytesPerSec: Long): String {
        return when {
            bytesPerSec < 1024 -> "$bytesPerSec B/s"
            bytesPerSec < 1024 * 1024 -> "${bytesPerSec / 1024} KB/s"
            else -> String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        }
    }

    private fun formatDuration(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    companion object {
        private const val TAG = "ServiceVpn"
        private const val CHANNEL_ID = "onetunnel_vpn_status"
        private const val NOTIF_ID = 4401

        const val ACTION_CONNECT = "com.onetunnel.app.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.onetunnel.app.ACTION_DISCONNECT"
        const val ACTION_RECONNECT = "com.onetunnel.app.ACTION_RECONNECT"
        const val EXTRA_PROFILE_ID = "extra_profile_id"
    }
}
