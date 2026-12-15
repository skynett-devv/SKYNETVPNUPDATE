package com.skyvpn.app.core

/**
 * OneRing WebSocket SNI method, as implemented by the patched Xray-core fork
 * bundled with SkynetVPN (zaiyin/xray-onering, Xray-core v26.11.9 + OneRing
 * patch, MPL-2.0).
 *
 * The method is encoded in [com.skyvpn.app.domain.model.VPNConfig.sni] as
 * `onering:<origin-domain>:<cover-domain>`. The core dials the cover domain
 * over WebSocket, sends the origin as the TLS SNI, and carries the cover name
 * in a private ClientHello extension (0xff00). Certificate verification stays
 * governed by the generated TLS settings. OneRing is only valid with
 * WebSocket transport + TLS security.
 */
object OneRing {

    const val PREFIX = "onering:"

    data class Parts(
        val origin: String,
        val cover: String
    )

    fun isOneRing(sni: String): Boolean = sni.startsWith(PREFIX)

    /**
     * Parses a well-formed `onering:<origin>:<cover>` value, mirroring the
     * core's `parseOneRing`: exactly three colon-separated parts and both
     * names must be DNS names (IP literals are rejected).
     * Returns null for non-OneRing values and for malformed OneRing values.
     */
    fun parse(sni: String): Parts? {
        if (!isOneRing(sni)) return null
        val bits = sni.split(":")
        if (bits.size != 3) return null
        val origin = bits[1]
        val cover = bits[2]
        if (!isDnsName(origin) || !isDnsName(cover)) return null
        return Parts(origin = origin, cover = cover)
    }

    private fun isDnsName(name: String): Boolean {
        if (name.isEmpty() || name.length > 253) return false
        if (isIpLiteral(name)) return false
        return name.split(".").all { label ->
            label.length in 1..63 &&
                label.first() != '-' &&
                label.last() != '-' &&
                label.all { c ->
                    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-'
                }
        }
    }

    private fun isIpLiteral(name: String): Boolean {
        // ':' cannot occur in a part (values are split on ':'), so only the
        // dotted-quad IPv4 form needs checking here.
        val octets = name.split(".")
        if (octets.size != 4) return false
        return octets.all { octet ->
            octet.isNotEmpty() &&
                octet.length <= 3 &&
                octet.all(Char::isDigit) &&
                (octet.toIntOrNull() ?: 256) <= 255
        }
    }
}
