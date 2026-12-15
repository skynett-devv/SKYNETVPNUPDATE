package com.skyvpn.app.core

import com.skyvpn.app.domain.model.SecurityType
import com.skyvpn.app.domain.model.TransportType
import com.skyvpn.app.domain.model.VPNConfig
import com.skyvpn.app.domain.model.VPNProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayCoreManagerOneRingTest {

    private fun vmess(
        sni: String,
        address: String = "origin.example",
        host: String = ""
    ): VPNConfig = VPNConfig(
        name = "test",
        protocol = VPNProtocol.VMESS,
        address = address,
        port = 443,
        uuid = "00000000-0000-0000-0000-000000000000",
        transportType = TransportType.WEBSOCKET,
        host = host,
        path = "/hello",
        sni = sni,
        security = SecurityType.TLS
    )

    @Test
    fun oneRingDialsCoverAndPassesRawServerName() {
        val json = XrayCoreManager.generateXrayConfig(
            vmess(sni = "onering:origin.example:cover.example")
        )
        // Outbound dials the cover domain...
        assertTrue(json.contains("\"address\": \"cover.example\""))
        // ...TLS serverName keeps the raw OneRing value for the patched core...
        assertTrue(json.contains("\"serverName\": \"onering:origin.example:cover.example\""))
        // ...and the WebSocket Host falls back to the origin, never the raw value.
        assertTrue(json.contains("\"Host\": \"origin.example\""))
        assertFalse(json.contains("\"Host\": \"onering:"))
    }

    @Test
    fun oneRingKeepsExplicitHost() {
        val json = XrayCoreManager.generateXrayConfig(
            vmess(
                sni = "onering:origin.example:cover.example",
                host = "explicit.example"
            )
        )
        assertTrue(json.contains("\"Host\": \"explicit.example\""))
    }

    @Test
    fun vlessOneRingDialsCover() {
        val config = VPNConfig(
            protocol = VPNProtocol.VLESS,
            address = "origin.example",
            port = 443,
            uuid = "00000000-0000-0000-0000-000000000000",
            transportType = TransportType.WEBSOCKET,
            path = "/hello",
            sni = "onering:origin.example:cover.example",
            security = SecurityType.TLS
        )
        val json = XrayCoreManager.generateXrayConfig(config)
        assertTrue(json.contains("\"address\": \"cover.example\""))
        assertTrue(json.contains("\"serverName\": \"onering:origin.example:cover.example\""))
    }

    @Test
    fun ordinaryConfigIsUnchanged() {
        val json = XrayCoreManager.generateXrayConfig(
            vmess(sni = "origin.example", address = "origin.example")
        )
        assertTrue(json.contains("\"address\": \"origin.example\""))
        assertTrue(json.contains("\"serverName\": \"origin.example\""))
        assertTrue(json.contains("\"Host\": \"origin.example\""))
    }
}
