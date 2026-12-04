package com.onetunnel.app.vpn

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.onetunnel.app.R
import com.onetunnel.app.data.TunnelStateRepository
import com.onetunnel.app.model.TunnelStatus
import com.onetunnel.app.ui.MainActivity

@RequiresApi(Build.VERSION_CODES.N)
class OneTunnelTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val current = TunnelStateRepository.status.value
        val isActive = current is TunnelStatus.Connected ||
            current is TunnelStatus.Connecting ||
            current is TunnelStatus.Reconnecting

        if (isActive) {
            val stopIntent = Intent(this, ServiceVpn::class.java).apply {
                action = ServiceVpn.ACTION_DISCONNECT
            }
            startService(stopIntent)
            syncTileState()
            return
        }

        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            val activityIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(MainActivity.EXTRA_AUTO_CONNECT, true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(
                    android.app.PendingIntent.getActivity(
                        this,
                        202,
                        activityIntent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(activityIntent)
            }
            return
        }

        val startIntent = Intent(this, ServiceVpn::class.java).apply {
            action = ServiceVpn.ACTION_CONNECT
        }
        ContextCompat.startForegroundService(this, startIntent)
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        when (val status = TunnelStateRepository.status.value) {
            is TunnelStatus.Connected -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = status.profileName
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.status_connected)
                }
            }
            is TunnelStatus.Connecting, is TunnelStatus.Reconnecting -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.app_name)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.status_connecting)
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.app_name)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.status_disconnected)
                }
            }
        }
        tile.updateTile()
    }
}
