package com.skyvpn.app.domain.model

enum class VPNProtocol {
    VMESS, VLESS, TROJAN, SHADOWSOCKS, SOCKS, HTTP, SSH
}

enum class TransportType {
    TCP, WEBSOCKET, GRPC, HTTP_UPGRADE, HTTP2
}

enum class SecurityType {
    NONE, TLS, REALITY
}

enum class VPNConfigSource {
    MANUAL, FREE
}

data class VPNConfig(
    val id: Long = 0,
    val name: String = "",
    val protocol: VPNProtocol = VPNProtocol.VMESS,
    val address: String = "",
    val port: Int = 443,
    val uuid: String = "",
    val alterId: Int = 0,
    val flow: String = "",
    val encryption: String = "",
    val transportType: TransportType = TransportType.TCP,
    val host: String = "",
    val path: String = "",
    val sni: String = "",
    val security: SecurityType = SecurityType.TLS,
    val publicKey: String = "",
    val shortId: String = "",
    val serverName: String = "",
    val fingerprint: String = "",
    val spiderX: String = "",
    val username: String = "",
    val password: String = "",
    val method: String = "",
    val payload: String = "",
    val proxyHost: String = "",
    val rawConfig: String = "",
    val isLocked: Boolean = false,
    val lockPassword: String = "",
    val isExpired: Boolean = false,
    val expireDate: Long = 0,
    val watermark: String = "",
    val dnsRemote: String = "8.8.8.8",
    val dnsRemote2: String = "",
    val slowdnsNs: String = "",
    val slowdnsKey: String = "",
    val isPinned: Boolean = false,
    val source: VPNConfigSource = VPNConfigSource.MANUAL,
    val freeAccountId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val isFreeAccount: Boolean
        get() = source == VPNConfigSource.FREE

    val hasSlowDns: Boolean
        get() = slowdnsNs.isNotBlank() && slowdnsKey.isNotBlank()

    val isSsh: Boolean
        get() = protocol == VPNProtocol.SSH

    /** Parsed `proxyHost` in `host:port` form, or null when unset/invalid. */
    val proxyEndpoint: Pair<String, Int>?
        get() {
            if (proxyHost.isBlank()) return null
            val trimmed = proxyHost.trim()
            val colon = trimmed.lastIndexOf(':')
            if (colon <= 0) return null
            val proxyPort = trimmed.substring(colon + 1).toIntOrNull() ?: return null
            if (proxyPort !in 1..65535) return null
            val host = trimmed.substring(0, colon).trim()
            if (host.isBlank()) return null
            return host to proxyPort
        }
}

data class ServerInfo(
    val ping: Long = -1,
    val isConnected: Boolean = false,
    val isAvailable: Boolean = true
)
