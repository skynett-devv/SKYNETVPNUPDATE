package com.skyvpn.app.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.skyvpn.app.domain.model.ConnectionState
import com.skyvpn.app.domain.model.ConnectionStatus
import com.skyvpn.app.domain.repository.ConnectionStateRepository
import com.skyvpn.app.domain.repository.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SkyTileService : TileService() {

    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var connectionStateRepository: ConnectionStateRepository

    private var listenScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        render(connectionStateRepository.connectionState.value)
        listenScope = CoroutineScope(Dispatchers.Main).also { scope ->
            scope.launch {
                connectionStateRepository.connectionState.collect { state ->
                    render(state)
                }
            }
        }
    }

    override fun onStopListening() {
        listenScope?.cancel()
        listenScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val state = connectionStateRepository.connectionState.value
        val intent = Intent(this, SkyVPNService::class.java)
        when (state.status) {
            ConnectionStatus.CONNECTED,
            ConnectionStatus.CONNECTING,
            ConnectionStatus.RECONNECTING -> {
                intent.action = SkyVPNService.ACTION_DISCONNECT
                startService(intent)
            }
            else -> {
                CoroutineScope(Dispatchers.IO).launch {
                    val lastConfigId = settingsRepository.getLastUsedConfigId()
                    if (lastConfigId > 0) {
                        intent.action = SkyVPNService.ACTION_CONNECT
                        intent.putExtra(SkyVPNService.EXTRA_CONFIG_ID, lastConfigId)
                        ContextCompat.startForegroundService(this@SkyTileService, intent)
                    }
                }
            }
        }
    }

    private fun render(state: ConnectionState) {
        val tile = qsTile ?: return
        val (tileState, subtitle) = uiState(state)
        tile.state = tileState
        tile.contentDescription = subtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.updateTile()
    }

    companion object {
        /** Asks the system to re-bind the tile so it re-reads the latest state. */
        fun requestUpdate(context: Context) {
            TileService.requestListeningState(
                context,
                ComponentName(context, SkyTileService::class.java)
            )
        }

        /** Maps a connection state to (tile state, subtitle text) for the QS panel. */
        fun uiState(state: ConnectionState): Pair<Int, String> = when (state.status) {
            ConnectionStatus.CONNECTED -> Tile.STATE_ACTIVE to
                (state.activeConfig?.name?.takeIf { it.isNotBlank() } ?: "Terhubung")
            ConnectionStatus.CONNECTING -> Tile.STATE_ACTIVE to "Menyambung…"
            ConnectionStatus.RECONNECTING -> Tile.STATE_ACTIVE to "Menyambung ulang…"
            ConnectionStatus.DISCONNECTING -> Tile.STATE_INACTIVE to "Memutus…"
            ConnectionStatus.ERROR -> Tile.STATE_INACTIVE to "Gagal terhubung"
            ConnectionStatus.DISCONNECTED -> Tile.STATE_INACTIVE to "Tidak terhubung"
        }
    }
}
