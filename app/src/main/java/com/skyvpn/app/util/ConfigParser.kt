package com.skyvpn.app.util

import android.net.Uri
import com.skyvpn.app.core.OneRing
import com.skyvpn.app.domain.model.SecurityType
import com.skyvpn.app.domain.model.TransportType
import com.skyvpn.app.domain.model.VPNConfig
import com.skyvpn.app.domain.model.VPNProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

object ConfigParser {

    fun parseConfigs(rawText: String): List<VPNConfig> {
        val normalized = rawText.trim()
        if (normalized.isEmpty()) return emptyList()

        val direct = parseConfig(normalized)
        if (direct != null) return listOf(direct)

        val subscriptionText = decodeSubscription(normalized) ?: normalized
        return subscriptionText
            .lines()
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { parseConfig(it) }
            .toList()
    }

    fun parseConfig(raw: String): VPNConfig? {
        val trimmed = raw.trim()
        return try {
            val config = when {
                ConfigExporter.isProtectedExport(trimmed) -> parseProtected(trimmed)
                trimmed.startsWith("vmess://") -> parseVMess(trimmed)
                trimmed.startsWith("vless://") -> parseVLESS(trimmed)
                trimmed.startsWith("trojan://") -> parseTrojan(trimmed)
                trimmed.startsWith("ss://") || trimmed.startsWith("shadowsocks://") -> parseShadowsocks(trimmed)
                trimmed.startsWith("socks://") -> parseSocks(trimmed)
                trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) ->
                    parseHTTP(trimmed)
                trimmed.startsWith("ssh://", ignoreCase = true) -> parseSSHUri(trimmed)
                isBareSshAccount(trimmed) -> parseSshAccountLine(trimmed)
                trimmed.startsWith("{") -> parseXrayJSON(trimmed)
                else -> {
                    Timber.w("Unknown config format")
                    null
                }
            }
            config?.takeIf { getValidationError(it) == null }
        } catch (e: Exception) {
            Timber.e(e, "Error parsing config")
            null
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun parseVMess(raw: String): VPNConfig? {
        val encoded = raw.removePrefix("vmess://")
        val json = decodeBase64ToString(encoded) ?: return null
        val obj = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()

        val ps = obj?.jsonString("ps") ?: extractJsonString(json, "ps")
        val add = obj?.jsonString("add") ?: extractJsonString(json, "add")
        val port = obj?.jsonInt("port") ?: extractJsonInt(json, "port", 443)
        val id = obj?.jsonString("id") ?: extractJsonString(json, "id")
        val aid = obj?.jsonInt("aid") ?: extractJsonInt(json, "aid", 0)
        val net = obj?.jsonString("net", "tcp") ?: extractJsonString(json, "net", "tcp")
        val host = obj?.jsonString("host") ?: extractJsonString(json, "host")
        val path = obj?.jsonString("path") ?: extractJsonString(json, "path")
        val tls = obj?.jsonString("tls") ?: extractJsonString(json, "tls", "")
        val sni = obj?.jsonString("sni") ?: extractJsonString(json, "sni")
        val slowdns = obj?.jsonString("slowdns") ?: extractJsonString(json, "slowdns")
        val slowdnskey = obj?.jsonString("slowdnskey") ?: extractJsonString(json, "slowdnskey")

        return VPNConfig(
            name = ps.ifEmpty { add },
            protocol = VPNProtocol.VMESS,
            address = add,
            port = port,
            uuid = id,
            alterId = aid,
            transportType = parseTransport(net),
            host = host,
            path = path,
            sni = sni,
            security = if (tls == "tls") SecurityType.TLS else SecurityType.NONE,
            slowdnsNs = slowdns,
            slowdnsKey = slowdnskey,
            rawConfig = raw
        )
    }

    private fun parseVLESS(raw: String): VPNConfig? {
        val uri = Uri.parse(raw)
        val uuid = uri.userInfo ?: return null
        val address = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val params = uri.queryParameterNames.associateWith { uri.getQueryParameter(it) ?: "" }

        return VPNConfig(
            name = uri.fragment ?: address,
            protocol = VPNProtocol.VLESS,
            address = address,
            port = port,
            uuid = uuid,
            flow = params["flow"] ?: "",
            transportType = parseTransport(params["type"] ?: "tcp"),
            host = params["host"] ?: "",
            path = params["path"] ?: "",
            sni = params["sni"] ?: "",
            security = when (params["security"]) {
                "tls" -> SecurityType.TLS
                "reality" -> SecurityType.REALITY
                else -> SecurityType.NONE
            },
            publicKey = params["pbk"] ?: "",
            shortId = params["sid"] ?: "",
            fingerprint = params["fp"] ?: "",
            spiderX = params["spx"] ?: "",
            slowdnsNs = params["slowdns"] ?: "",
            slowdnsKey = params["slowdnskey"] ?: "",
            serverName = params["sni"] ?: "",
            rawConfig = raw
        )
    }

    private fun parseTrojan(raw: String): VPNConfig? {
        val uri = Uri.parse(raw)
        val password = uri.userInfo ?: return null
        val address = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val params = uri.queryParameterNames.associateWith { uri.getQueryParameter(it) ?: "" }

        return VPNConfig(
            name = uri.fragment ?: address,
            protocol = VPNProtocol.TROJAN,
            address = address,
            port = port,
            password = password,
            transportType = parseTransport(params["type"] ?: "tcp"),
            host = params["host"] ?: "",
            path = params["path"] ?: "",
            sni = params["sni"] ?: "",
            security = when (params["security"]) {
                "tls" -> SecurityType.TLS
                "reality" -> SecurityType.REALITY
                else -> SecurityType.NONE
            },
            publicKey = params["pbk"] ?: "",
            shortId = params["sid"] ?: "",
            fingerprint = params["fp"] ?: "",
            rawConfig = raw
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun parseShadowsocks(raw: String): VPNConfig? {
        val clean = raw.removePrefix("ss://").removePrefix("shadowsocks://")
        val parts = clean.split("#")
        val name = parts.getOrNull(1) ?: "SS Server"
        val encoded = parts[0]

        val atIdx = encoded.indexOf('@')
        val decoded: String
        val serverPart: String

        if (atIdx > 0) {
            decoded = encoded.substring(0, atIdx)
            serverPart = encoded.substring(atIdx + 1)
        } else {
            val fullConfig = decodeBase64ToString(encoded) ?: return null
            decoded = fullConfig
            val at = decoded.indexOf('@')
            if (at < 0) return null
            val credentials = decoded.substring(0, at)
            serverPart = decoded.substring(at + 1)
            val credentialParts = credentials.split(":", limit = 2)
            val method = credentialParts.getOrNull(0) ?: "aes-256-gcm"
            val password = credentialParts.getOrNull(1) ?: ""
            val serverParts = serverPart.split(":")
            return VPNConfig(
                name = name,
                protocol = VPNProtocol.SHADOWSOCKS,
                address = serverParts.getOrNull(0) ?: "",
                port = serverParts.getOrNull(1)?.toIntOrNull() ?: 443,
                method = method,
                password = password,
                rawConfig = raw
            )
        }

        val decodedCreds = decodeBase64ToString(decoded) ?: decoded

        val credParts = decodedCreds.split(":")
        val method = credParts.getOrNull(0) ?: "aes-256-gcm"
        val password = credParts.getOrNull(1) ?: ""
        val serverParts = serverPart.split(":")

        return VPNConfig(
            name = name,
            protocol = VPNProtocol.SHADOWSOCKS,
            address = serverParts.getOrNull(0) ?: "",
            port = serverParts.getOrNull(1)?.toIntOrNull() ?: 443,
            method = method,
            password = password,
            rawConfig = raw
        )
    }

    private fun parseSocks(raw: String): VPNConfig? {
        val uri = Uri.parse(raw)
        val address = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 1080

        return VPNConfig(
            name = uri.fragment ?: "SOCKS $address",
            protocol = VPNProtocol.SOCKS,
            address = address,
            port = port,
            username = uri.userInfo?.split(":")?.getOrNull(0) ?: "",
            password = uri.userInfo?.split(":")?.getOrNull(1) ?: "",
            rawConfig = raw
        )
    }

    private fun parseHTTP(raw: String): VPNConfig {
        val uri = Uri.parse(raw)
        return VPNConfig(
            name = uri.fragment ?: "HTTP ${uri.host}",
            protocol = VPNProtocol.HTTP,
            address = uri.host ?: "",
            port = uri.port.takeIf { it > 0 } ?: 80,
            username = uri.userInfo?.split(":")?.getOrNull(0) ?: "",
            password = uri.userInfo?.split(":")?.getOrNull(1) ?: "",
            rawConfig = raw
        )
    }

    private fun parseSSHUri(raw: String): VPNConfig? {
        val uri = Uri.parse(raw)
        val address = uri.host ?: return null
        val params = uri.queryParameterNames.associateWith { uri.getQueryParameter(it) ?: "" }
        val tls = params["security"].equals("tls", ignoreCase = true) ||
            params["ssl"].equals("tls", ignoreCase = true) ||
            params["ssl"].equals("true", ignoreCase = true) ||
            params["tls"].equals("true", ignoreCase = true)
        val userInfo = Uri.decode(uri.encodedUserInfo ?: uri.userInfo ?: "")
        val userParts = userInfo.split(":", limit = 2)

        return VPNConfig(
            name = uri.fragment ?: "SSH $address",
            protocol = VPNProtocol.SSH,
            address = address,
            port = uri.port.takeIf { it > 0 } ?: if (tls) 443 else 22,
            username = userParts.getOrNull(0) ?: "",
            password = userParts.getOrNull(1) ?: "",
            transportType = if (
                params["type"].equals("ws", ignoreCase = true) ||
                params["type"].equals("websocket", ignoreCase = true)
            ) TransportType.WEBSOCKET else TransportType.TCP,
            host = params["host"] ?: "",
            path = params["path"] ?: "",
            sni = params["sni"] ?: "",
            security = if (tls) SecurityType.TLS else SecurityType.NONE,
            payload = params["payload"] ?: "",
            proxyHost = params["proxy"] ?: "",
            rawConfig = raw
        )
    }

    // HTTP Custom account line: host:port@username:password[#name]
    private fun parseSshAccountLine(raw: String): VPNConfig? {
        val parts = raw.trim().split("#", limit = 2)
        val account = parts[0]
        val nameHint = parts.getOrNull(1)?.trim().orEmpty()
        val at = account.lastIndexOf('@')
        if (at <= 0) return null
        val left = account.substring(0, at)
        val right = account.substring(at + 1)
        val colon = left.lastIndexOf(':')
        if (colon <= 0) return null
        val host = left.substring(0, colon)
        val port = left.substring(colon + 1).toIntOrNull() ?: return null
        val userColon = right.indexOf(':')
        if (userColon <= 0) return null

        return VPNConfig(
            name = nameHint.ifBlank { "SSH $host" },
            protocol = VPNProtocol.SSH,
            address = host,
            port = port,
            username = right.substring(0, userColon),
            password = right.substring(userColon + 1),
            security = SecurityType.NONE,
            transportType = TransportType.TCP,
            rawConfig = raw
        )
    }

    private fun isBareSshAccount(raw: String): Boolean {
        if (raw.contains("://") || raw.contains(' ') || raw.contains('\n')) return false
        val account = raw.substringBefore('#')
        val at = account.lastIndexOf('@')
        if (at <= 0) return false
        val left = account.substring(0, at)
        val right = account.substring(at + 1)
        val colon = left.lastIndexOf(':')
        if (colon <= 0) return false
        val port = left.substring(colon + 1).toIntOrNull() ?: return false
        if (port !in 1..65535) return false
        return right.indexOf(':') > 0
    }

    private fun parseXrayJSON(raw: String): VPNConfig? {
        Timber.w("Raw Xray JSON import is not supported yet")
        return null
    }

    private fun parseProtected(raw: String): VPNConfig? {
        val standard = ConfigExporter.decodeProtected(raw) ?: return null
        return parseConfig(standard)?.copy(
            isLocked = true,
            lockPassword = "protected",
            rawConfig = raw
        )
    }

    private fun parseTransport(net: String): TransportType {
        return when (net.lowercase()) {
            "ws", "websocket" -> TransportType.WEBSOCKET
            "grpc" -> TransportType.GRPC
            "httpupgrade" -> TransportType.HTTP_UPGRADE
            "h2", "http" -> TransportType.HTTP2
            else -> TransportType.TCP
        }
    }

    private fun extractJsonString(json: String, key: String, default: String = ""): String {
        val pattern = "\"$key\"\\s*:\\s*\"([^\"]*)\""
        val match = Regex(pattern).find(json)
        return match?.groupValues?.getOrNull(1) ?: default
    }

    private fun extractJsonInt(json: String, key: String, default: Int = 0): Int {
        val pattern = "\"$key\"\\s*:\\s*(\\d+)"
        val match = Regex(pattern).find(json)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: default
    }

    private fun kotlinx.serialization.json.JsonObject.jsonString(key: String, default: String = ""): String =
        get(key)?.jsonPrimitive?.toString()?.removeSurrounding("\"") ?: default

    private fun kotlinx.serialization.json.JsonObject.jsonInt(key: String): Int? =
        get(key)?.jsonPrimitive?.intOrNull

    fun getValidationError(config: VPNConfig): String? {
        if (config.address.isBlank()) return "server address is empty"
        if (config.port !in 1..65535) return "server port is invalid"
        if (config.protocol != VPNProtocol.SSH && OneRing.isOneRing(config.sni)) {
            if (OneRing.parse(config.sni) == null) {
                return "Invalid OneRing SNI (expected onering:<origin>:<cover>)"
            }
            if (config.transportType != TransportType.WEBSOCKET) {
                return "OneRing requires WebSocket transport"
            }
            if (config.security != SecurityType.TLS) {
                return "OneRing requires TLS security"
            }
        }
        return when (config.protocol) {
            VPNProtocol.VMESS, VPNProtocol.VLESS ->
                if (config.uuid.isBlank()) "UUID is empty" else null
            VPNProtocol.TROJAN ->
                if (config.password.isBlank()) "password is empty" else null
            VPNProtocol.SHADOWSOCKS ->
                if (config.method.isBlank() || config.password.isBlank()) "Shadowsocks credentials are incomplete" else null
            VPNProtocol.SOCKS, VPNProtocol.HTTP -> null
            VPNProtocol.SSH -> when {
                config.username.isBlank() -> "SSH username is empty"
                config.password.isBlank() -> "SSH password is empty"
                config.proxyHost.isNotBlank() && config.proxyEndpoint == null ->
                    "SSH proxy must be host:port"
                config.security == SecurityType.REALITY -> "SSH security must be NONE or TLS"
                config.transportType != TransportType.TCP &&
                    config.transportType != TransportType.WEBSOCKET ->
                    "SSH transport must be TCP or WebSocket"
                else -> null
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeSubscription(raw: String): String? {
        if (raw.contains("://")) return null
        return decodeBase64ToString(raw)
            ?.takeIf { decoded ->
                decoded.lineSequence().any { line ->
                    val trimmed = line.trim()
                    trimmed.startsWith("vmess://") ||
                        trimmed.startsWith("vless://") ||
                    trimmed.startsWith("trojan://") ||
                    trimmed.startsWith("ss://") ||
                        trimmed.startsWith("shadowsocks://") ||
                        trimmed.startsWith("ssh://") ||
                        isBareSshAccount(trimmed) ||
                        ConfigExporter.isProtectedExport(trimmed)
                }
            }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeBase64ToString(value: String): String? {
        val compact = value.trim().filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        val padded = compact.padEnd(compact.length + (4 - compact.length % 4) % 4, '=')
        return listOf(
            { Base64.decode(padded) },
            { Base64.UrlSafe.decode(padded) }
        ).firstNotNullOfOrNull { decode ->
            runCatching { decode().toString(Charsets.UTF_8) }.getOrNull()
        }
    }
}
