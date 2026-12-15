package com.skyvpn.app.service

import android.service.quicksettings.Tile
import com.skyvpn.app.domain.model.ConnectionState
import com.skyvpn.app.domain.model.ConnectionStatus
import com.skyvpn.app.domain.model.VPNConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class SkyTileServiceTest {

    @Test
    fun connectedShowsActiveWithConfigName() {
        val state = ConnectionState(
            status = ConnectionStatus.CONNECTED,
            activeConfig = VPNConfig(name = "Akun SG 1")
        )
        assertEquals(Tile.STATE_ACTIVE to "Akun SG 1", SkyTileService.uiState(state))
    }

    @Test
    fun connectedWithoutConfigShowsGenericLabel() {
        assertEquals(
            Tile.STATE_ACTIVE to "Terhubung",
            SkyTileService.uiState(ConnectionState(status = ConnectionStatus.CONNECTED))
        )
    }

    @Test
    fun transitionalStatesAreActiveWithProgressText() {
        assertEquals(
            Tile.STATE_ACTIVE to "Menyambung…",
            SkyTileService.uiState(ConnectionState(status = ConnectionStatus.CONNECTING))
        )
        assertEquals(
            Tile.STATE_ACTIVE to "Menyambung ulang…",
            SkyTileService.uiState(ConnectionState(status = ConnectionStatus.RECONNECTING))
        )
        assertEquals(
            Tile.STATE_INACTIVE to "Memutus…",
            SkyTileService.uiState(ConnectionState(status = ConnectionStatus.DISCONNECTING))
        )
    }

    @Test
    fun disconnectedAndErrorAreInactive() {
        assertEquals(
            Tile.STATE_INACTIVE to "Tidak terhubung",
            SkyTileService.uiState(ConnectionState(status = ConnectionStatus.DISCONNECTED))
        )
        assertEquals(
            Tile.STATE_INACTIVE to "Gagal terhubung",
            SkyTileService.uiState(ConnectionState(status = ConnectionStatus.ERROR))
        )
    }
}
