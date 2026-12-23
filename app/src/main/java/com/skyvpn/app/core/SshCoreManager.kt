package com.skyvpn.app.core

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import com.skyvpn.app.domain.model.SecurityType
import com.skyvpn.app.domain.model.TransportType
import com.skyvpn.app.domain.model.VPNConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * SSH tunnel core, equivalent to the SSH mode of HTTP Custom: log in to an
 * SSH (Dropbear/OpenSSH) server with username/password, optionally wrapped
 * in TLS (SSH SSL) and/or preceded by a custom HTTP payload (plain upgrade
 * or WebSocket upgrade), then expose a local SOCKS5 (and HTTP CONNECT)
 * proxy that forwards every connection as an SSH direct-tcpip channel.
 * TUNManager points the VPN TUN at that SOCKS proxy, same as for Xray.
 */
object SshCoreManager {

    const val LOCAL_SOCKS_HOST = "127.0.0.1"
    const val LOCAL_SOCKS_PORT = 10810
    const val LOCAL_HTTP_PORT = 10811

    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val CHANNEL_TIMEOUT_MS = 20_000
    private const val MAX_HTTP_HEADER_BYTES = 16 * 1024
    private const val MAX_WS_FRAME_BYTES = 16 * 1024 * 1024

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning

    private var session: Session? = null
    private var socksServer: ServerSocket? = null
    private var httpServer: ServerSocket? = null
    private var executor: ExecutorService? = null

    @Volatile
    private var running = false

    // JSch sessions are not safe for concurrent channel opens; tun2socks
    // opens many connections at once, so serialize open+connect.
    private val channelOpenLock = Any()

    @Volatile
    private var protectSocket: ((Socket) -> Boolean)? = null

    private var lastError: String? = null

    @Volatile
    private var serverBanner: String? = null

    /** Banner teks dari server SSH (seperti yang muncul di HTTP Custom). */
    fun getServerBanner(): String? = serverBanner

    private val daemonThreadFactory = ThreadFactory { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    fun initialize(protect: ((Socket) -> Boolean)? = null) {
        if (protect != null) protectSocket = protect
    }

    fun start(config: VPNConfig): Boolean {
        stop()
        serverBanner = null
        return try {
            val exec = Executors.newCachedThreadPool(daemonThreadFactory)
            executor = exec

            var ses: Session? = null
            var lastConnectError: Throwable? = null
            // One session only: connecting a second time on success leaks a
            // login slot, and many SSH accounts allow a single login
            // (the server then kills the first session).
            for (attempt in 0..1) {
                try {
                    ses = connectSession(config)
                    break
                } catch (e: Throwable) {
                    lastConnectError = e
                    Timber.w(e, "SSH connect attempt ${attempt + 1} failed")
                    if (attempt == 0) Thread.sleep(1_000)
                }
            }
            session = ses?.takeIf { it.isConnected }
                ?: throw IOException(
                    lastConnectError?.message
                        ?: "SSH session did not connect to ${config.address}:${config.port}",
                    lastConnectError
                )
            running = true

            socksServer = startServer(LOCAL_SOCKS_PORT, ::handleSocksClient, "ssh-socks")
            httpServer = startServer(LOCAL_HTTP_PORT, ::handleHttpClient, "ssh-http")

            lastError = null
            _isRunning.value = true
            Timber.i(
                "SSH core started for ${config.address}:${config.port} " +
                    "transport=${config.transportType} security=${config.security}"
            )
            true
        } catch (e: Throwable) {
            lastError = e.message ?: "Failed to start SSH core"
            Timber.e(e, "Failed to start SSH core")
            stop()
            false
        }
    }

    private fun connectSession(config: VPNConfig): Session {
        val jsch = JSch()
        val ses = jsch.getSession(
            config.username.ifBlank { "root" },
            config.address,
            config.port
        )
        ses.setPassword(config.password)
        ses.setUserInfo(PasswordUserInfo(config.password) { msg -> if (!msg.isNullOrBlank()) serverBanner = msg })
        // HTTP Custom has no known-hosts prompt; accept any host key.
        ses.setConfig("StrictHostKeyChecking", "no")
        ses.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        appendLegacyAlgorithms(ses)
        ses.setSocketFactory(SshSocketFactory(config, protectSocket))
        ses.setServerAliveInterval(30_000)
        ses.setTimeout(CONNECT_TIMEOUT_MS)
        ses.connect(CONNECT_TIMEOUT_MS)
        return ses
    }

    /** Old Dropbear/OpenSSH servers often only offer legacy algorithms. */
    private fun appendLegacyAlgorithms(ses: Session) {
        fun append(key: String, extra: String) {
            runCatching {
                val current = ses.getConfig(key)?.trimEnd(',')
                if (!current.isNullOrBlank()) {
                    ses.setConfig(key, "$current,$extra")
                }
            }
        }
        append(
            "kex",
            "diffie-hellman-group14-sha1,diffie-hellman-group1-sha1," +
                "diffie-hellman-group-exchange-sha1"
        )
        append("server_host_key", "ssh-rsa,ssh-dss")
        append("cipher.c2s", "aes128-cbc,aes192-cbc,aes256-cbc,3des-cbc")
        append("cipher.s2c", "aes128-cbc,aes192-cbc,aes256-cbc,3des-cbc")
        append("mac.c2s", "hmac-sha1")
        append("mac.s2c", "hmac-sha1")
    }

    /**
     * Answers password and keyboard-interactive prompts with the account
     * password. Must implement both interfaces: in this JSch version,
     * keyboard-interactive auth is skipped entirely when the UserInfo
     * does not also implement UIKeyboardInteractive.
     */
    private class PasswordUserInfo(
        private val password: String,
        private val onBanner: (String?) -> Unit = {}
    ) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String = ""

        override fun getPassword(): String = password

        override fun promptPassword(message: String?): Boolean = true

        override fun promptPassphrase(message: String?): Boolean = true

        override fun promptYesNo(message: String?): Boolean = true

        override fun promptKeyboardInteractive(
            destination: String?,
            name: String?,
            instruction: String?,
            prompt: Array<out String>?,
            echo: BooleanArray?
        ): Array<String> {
            // Sebagian server mengirim banner lewat instruction keyboard-interactive.
            val banner = listOfNotNull(name, instruction)
                .filter { it.isNotBlank() }.joinToString("\n")
            if (banner.isNotBlank()) onBanner(banner)
            return Array(prompt?.size ?: 0) { password }
        }

        override fun showMessage(message: String?) = onBanner(message)
    }

    fun stop() {
        running = false
        runCatching { socksServer?.close() }
        socksServer = null
        runCatching { httpServer?.close() }
        httpServer = null
        runCatching { session?.disconnect() }
        session = null
        runCatching { executor?.shutdownNow() }
        executor = null
        _isRunning.value = false
    }

    fun isSessionAlive(): Boolean = session?.isConnected == true

    fun getLastError(): String? = lastError

    private fun startServer(
        port: Int,
        handler: (Socket) -> Unit,
        name: String
    ): ServerSocket {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName(LOCAL_SOCKS_HOST), port), 50)
        Thread({
            while (running) {
                try {
                    val client = server.accept()
                    executor?.execute {
                        runCatching { handler(client) }
                            .onFailure { Timber.d(it, "SSH $name client failed") }
                    }
                } catch (e: Exception) {
                    if (running) Timber.w(e, "SSH $name accept failed")
                    break
                }
            }
        }, name).apply { isDaemon = true }.start()
        return server
    }

    // ---------- SSH channel plumbing ----------

    private class Tunnel(
        val channel: Channel,
        val input: InputStream,
        val output: OutputStream
    )

    private fun openTunnel(targetHost: String, targetPort: Int): Tunnel = synchronized(channelOpenLock) {
        val ses = session?.takeIf { it.isConnected }
            ?: throw IOException("SSH session is not connected")
        val channel = ses.openChannel("direct-tcpip") as ChannelDirectTCPIP
        channel.setHost(targetHost)
        channel.setPort(targetPort)
        // JSch expects getInputStream() before connect() for direct-tcpip.
        val input = channel.getInputStream()
        channel.connect(CHANNEL_TIMEOUT_MS)
        if (!channel.isConnected) {
            runCatching { channel.disconnect() }
            throw IOException("SSH channel open failed for $targetHost:$targetPort")
        }
        val output = channel.getOutputStream()
        return Tunnel(channel, input, output)
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n == -1) break
            if (n > 0) {
                output.write(buffer, 0, n)
                output.flush()
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n == -1) throw EOFException("Unexpected end of stream")
            total += n
        }
    }

    private fun relay(client: Socket, tunnel: Tunnel, clientInput: InputStream) {
        val clientOutput = client.getOutputStream()
        val finished = AtomicInteger(0)

        fun teardown() {
            runCatching { client.close() }
            runCatching { tunnel.channel.disconnect() }
        }

        fun directionFinished(halfClose: () -> Unit) {
            if (finished.incrementAndGet() >= 2) {
                teardown()
            } else {
                runCatching(halfClose)
            }
        }

        val toSsh = Thread({
            try {
                pipe(clientInput, tunnel.output)
            } catch (e: Exception) {
                Timber.d(e, "SSH relay client->ssh ended")
            } finally {
                // Client sent everything: EOF the channel, keep reading the reply.
                directionFinished { tunnel.output.close() }
            }
        }, "ssh-relay-up").apply { isDaemon = true }
        toSsh.start()

        try {
            pipe(tunnel.input, clientOutput)
        } catch (e: Exception) {
            Timber.d(e, "SSH relay ssh->client ended")
        } finally {
            directionFinished { client.shutdownOutput() }
        }
    }

    // ---------- Local SOCKS5 proxy ----------

    private fun handleSocksClient(client: Socket) {
        client.use {
            client.tcpNoDelay = true
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val output = client.getOutputStream()

            if (input.read() != 5) return
            val methodCount = input.read()
            if (methodCount <= 0) return
            repeat(methodCount) {
                if (input.read() == -1) return
            }
            output.write(byteArrayOf(5, 0))
            output.flush()

            if (input.read() != 5) return
            val command = input.read()
            input.read() // reserved
            val atyp = input.read()
            if (command == -1 || atyp == -1) return

            val host = when (atyp) {
                1 -> {
                    val bytes = ByteArray(4)
                    readFully(input, bytes)
                    InetAddress.getByAddress(bytes).hostAddress ?: return
                }
                3 -> {
                    val len = input.read()
                    if (len <= 0) return
                    val bytes = ByteArray(len)
                    readFully(input, bytes)
                    String(bytes, Charsets.UTF_8)
                }
                4 -> {
                    val bytes = ByteArray(16)
                    readFully(input, bytes)
                    (InetAddress.getByAddress(bytes) as? Inet6Address)?.hostAddress ?: return
                }
                else -> {
                    writeSocksReply(output, 8)
                    return
                }
            }
            val portHigh = input.read()
            val portLow = input.read()
            if (portHigh < 0 || portLow < 0) return
            val port = (portHigh shl 8) or portLow

            if (command != 1) {
                // Only CONNECT is supported over SSH (no UDP associate).
                writeSocksReply(output, 7)
                return
            }

            val tunnel = try {
                openTunnel(host, port)
            } catch (e: Exception) {
                Timber.d(e, "SSH SOCKS open failed for $host:$port")
                writeSocksReply(output, 1)
                return
            }
            try {
                writeSocksReply(output, 0)
                client.soTimeout = 0
                relay(client, tunnel, input)
            } finally {
                runCatching { tunnel.channel.disconnect() }
            }
        }
    }

    private fun writeSocksReply(output: OutputStream, reply: Int) {
        output.write(
            byteArrayOf(
                5, reply.toByte(), 0, 1,
                127, 0, 0, 1, 0, 0
            )
        )
        output.flush()
    }

    // ---------- Local HTTP proxy (health check + plain HTTP) ----------

    private fun handleHttpClient(client: Socket) {
        client.use {
            client.tcpNoDelay = true
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val header = readHttpHeaderBlock(input) ?: return
            val headerText = String(header, Charsets.UTF_8)
            val lines = headerText.lineSequence().toList()
            val firstLine = lines.firstOrNull().orEmpty()
            val parts = firstLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            var forwardHeader: ByteArray? = null

            val tunnel = try {
                if (method.equals("CONNECT", ignoreCase = true)) {
                    val colon = target.lastIndexOf(':')
                    if (colon <= 0) return
                    val host = target.substring(0, colon)
                    val port = target.substring(colon + 1).toIntOrNull() ?: return
                    openTunnel(host, port)
                } else {
                    val uri = runCatching { URI(target) }.getOrNull()
                    val hostHeader = lines.firstOrNull {
                        it.startsWith("Host:", ignoreCase = true)
                    }?.substringAfter(':')?.trim().orEmpty()
                    val host = uri?.host ?: hostHeader.substringBefore(':')
                    if (host.isNullOrBlank()) return
                    val port = uri?.port?.takeIf { it > 0 } ?: 80
                    forwardHeader = rewriteAbsoluteRequestLine(header, method, uri)
                    openTunnel(host, port)
                }
            } catch (e: Exception) {
                Timber.d(e, "SSH HTTP open failed for $target")
                runCatching {
                    output.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    output.flush()
                }
                return
            }

            try {
                if (method.equals("CONNECT", ignoreCase = true)) {
                    output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    output.flush()
                } else {
                    tunnel.output.write(forwardHeader ?: header)
                    tunnel.output.flush()
                }
                client.soTimeout = 0
                relay(client, tunnel, input)
            } finally {
                runCatching { tunnel.channel.disconnect() }
            }
        }
    }

    /** Proxy-style absolute URI (`GET http://host/path`) -> origin-form (`GET /path`). */
    private fun rewriteAbsoluteRequestLine(header: ByteArray, method: String, uri: URI?): ByteArray {
        if (uri?.host == null) return header
        val text = String(header, Charsets.UTF_8)
        val lineEnd = text.indexOf('\n')
        if (lineEnd < 0) return header
        val path = uri.rawPath?.ifBlank { "/" } ?: "/"
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        val originForm = "$method $path$query HTTP/1.1"
        return (originForm + "\r\n" + text.substring(lineEnd + 1)).toByteArray(Charsets.UTF_8)
    }

    /** Reads one HTTP header block byte-exactly (no body bytes consumed). */
    private fun readHttpHeaderBlock(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var lastFour = 0
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            lastFour = (lastFour shl 8) or b
            if (lastFour == 0x0D0A0D0A || (b == 0x0A && out.size() >= 2 && lastTwoLf(out))) {
                return out.toByteArray()
            }
            if (out.size() > MAX_HTTP_HEADER_BYTES) return null
        }
    }

    private fun lastTwoLf(out: ByteArrayOutputStream): Boolean {
        val bytes = out.toByteArray()
        val n = bytes.size
        return n >= 2 && bytes[n - 2] == 0x0A.toByte() && bytes[n - 1] == 0x0A.toByte()
    }

    // ---------- Socket factory: TLS / payload / WebSocket upgrade ----------

    private fun effectiveSni(config: VPNConfig, fallback: String): String =
        config.sni.ifBlank { config.host }.ifBlank { fallback }

    private fun isIpLiteral(value: String): Boolean =
        value.contains(':') || value.all { it.isDigit() || it == '.' }

    private fun renderPayload(template: String, config: VPNConfig): String {
        val sni = effectiveSni(config, config.address)
        val protocol = if (config.security == SecurityType.TLS) "https" else "http"
        return template
            .replace("\\r\\n", "\r\n")
            .replace("\\n", "\n")
            .replace("[host_port]", "${config.address}:${config.port}")
            .replace("[host_data]", config.address)
            .replace("[host]", config.host.ifBlank { sni })
            .replace("[port]", config.port.toString())
            .replace("[sni]", sni)
            // [protocol] punya dua arti di HTTP Custom: skema sebelum
            // "://" ("GET [protocol]://[host]/ HTTP/1.1") dan versi HTTP
            // di akhir request line ("PATCH /ssh-ws [protocol]").
            // Yang kedua dulu selalu salah dirender jadi "http",
            // sehingga request line-nya invalid (Cloudflare balas 400).
            .replace("[protocol]://", "$protocol://")
            .replace("[protocol]", "HTTP/1.1")
            .replace(
                "[ua]",
                "Mozilla/5.0 (Linux; Android 10; SM-G981B) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/80.0.3987.132 Mobile Safari/537.36"
            )
            // [split] HTTP Custom memisahkan bagian payload yang dikirim
            // satu per satu; di sini semua bagian dikirim sekali jalan
            // (pipelined), yang didukung server depan Cloudflare/nginx.
            .replace("[split]", "")
            .replace("[crlf]", "\r\n")
            .replace("[lf]", "\n")
    }

    private fun defaultWebSocketPayload(
        config: VPNConfig,
        pathOverride: String? = null,
        hostOverride: String? = null
    ): String {
        val rawPath = pathOverride?.ifBlank { null }
            ?: config.path.ifBlank { "/" }
        val path = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        val hostHeader = hostOverride?.ifBlank { null }
            ?: config.host.ifBlank { effectiveSni(config, config.address) }
        val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val key = Base64.getEncoder().encodeToString(keyBytes)
        return "GET $path HTTP/1.1\r\n" +
            "Host: $hostHeader\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "\r\n"
    }

    private fun generatedConnectPayload(config: VPNConfig): String =
        "CONNECT ${config.address}:${config.port} HTTP/1.1\r\n" +
            "Host: ${config.address}:${config.port}\r\n" +
            "\r\n"

    /** Signals that the front server answered the upgrade with a redirect to follow. */
    private class RedirectSignal(
        val location: String,
        statusLine: String
    ) : IOException(statusLine)

    private class SshSocketFactory(
        private val config: VPNConfig,
        private val protect: ((Socket) -> Boolean)?
    ) : SocketFactory {

        override fun createSocket(host: String, port: Int): Socket {
            val proxy = config.proxyEndpoint
            // Mode proxy dulu langsung gagal pada 301/302 dari server depan
            // (nginx/Cloudflare "Always HTTPS": CONNECT plain HTTP dibalas
            // 301 ke https://...). Ikuti redirect itu sama seperti mode
            // langsung: sambung ulang ke Location (TLS bila https), lalu
            // CONNECT/payload dikirim ulang di koneksi baru.
            var endpointHost = proxy?.first ?: host
            var endpointPort = proxy?.second ?: port
            var useTls = config.security == SecurityType.TLS
            var sniOverride: String? = null
            var wsPathOverride: String? = null
            var wsHostOverride: String? = null
            var redirects = 0
            while (true) {
                try {
                    return attemptConnect(
                        endpointHost = endpointHost,
                        endpointPort = endpointPort,
                        useTls = useTls,
                        sniOverride = sniOverride,
                        wsPathOverride = wsPathOverride,
                        wsHostOverride = wsHostOverride
                    )
                } catch (e: RedirectSignal) {
                    if (++redirects > 3) {
                        throw IOException(
                            "SSH upgrade redirect loop (${e.message}) " +
                                "last Location: ${e.location} via $endpointHost:$endpointPort",
                            e
                        )
                    }
                    val location = runCatching { URI(e.location.trim()) }.getOrNull()
                        ?: throw IOException("Invalid redirect Location: ${e.location}", e)
                    val scheme = location.scheme?.lowercase()
                    if (!location.host.isNullOrBlank()) {
                        endpointHost = location.host
                        endpointPort = location.port.takeIf { it > 0 }
                            ?: when (scheme) {
                                "https" -> 443
                                "http" -> 80
                                else -> endpointPort
                            }
                        sniOverride = location.host
                        wsHostOverride = location.host
                    }
                    if (scheme == "https") {
                        useTls = true
                    } else if (scheme == "http") {
                        useTls = false
                    }
                    val newPath = location.rawPath?.let { raw ->
                        if (location.rawQuery != null) "$raw?${location.rawQuery}" else raw
                    }
                    if (!newPath.isNullOrBlank()) {
                        wsPathOverride = newPath
                    }
                    Timber.w(
                        "SSH upgrade redirect: ${e.message} -> ${e.location} " +
                            "(viaProxy=${proxy != null}, endpoint=$endpointHost:$endpointPort, tls=$useTls)"
                    )
                }
            }
        }

        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()

        private fun attemptConnect(
            endpointHost: String,
            endpointPort: Int,
            useTls: Boolean,
            sniOverride: String?,
            wsPathOverride: String?,
            wsHostOverride: String?
        ): Socket {
            val raw = Socket()
            raw.tcpNoDelay = true
            protect?.invoke(raw)?.let { protected ->
                if (!protected) Timber.w("VpnService.protect() returned false for SSH socket")
            }
            var socket: Socket = raw
            try {
                raw.connect(InetSocketAddress(endpointHost, endpointPort), CONNECT_TIMEOUT_MS)
                if (useTls) {
                    socket = wrapTls(raw, endpointHost, endpointPort, sniOverride)
                }
                val (finalIn, finalOut) = exchangePayload(socket, wsPathOverride, wsHostOverride)
                return StreamSocket(socket, finalIn, finalOut)
            } catch (e: Throwable) {
                runCatching { socket.close() }
                throw e
            }
        }

        private fun wrapTls(raw: Socket, host: String, port: Int, sniOverride: String?): Socket {
            // SSH-SSL (stunnel/HAProxy) servers almost always present a
            // self-signed certificate for the SNI/bug host, and HTTP
            // Custom accepts it. The platform default trust manager plus
            // HTTPS endpoint identification rejected every such server,
            // so trust any certificate here and keep only the SNI.
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAll, SecureRandom())
            val factory = sslContext.socketFactory
            val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
            val sni = sniOverride?.takeIf { it.isNotBlank() } ?: effectiveSni(config, host)
            if (sni.isNotBlank() && !isIpLiteral(sni)) {
                val params = ssl.sslParameters
                params.serverNames = listOf(SNIHostName(sni))
                params.endpointIdentificationAlgorithm = null
                ssl.sslParameters = params
            }
            ssl.soTimeout = CONNECT_TIMEOUT_MS
            ssl.startHandshake()
            ssl.soTimeout = 0
            Timber.i("SSH TLS handshake ok (SNI=$sni)")
            return ssl
        }

        private class HttpResponseInfo(
            val status: Int,
            val statusLine: String,
            val location: String?,
            val endedCleanly: Boolean
        )

        private val redirectCodes = setOf(301, 302, 303, 307, 308)

        private fun exchangePayload(
            socket: Socket,
            wsPathOverride: String?,
            wsHostOverride: String?
        ): Pair<InputStream, OutputStream> {
            val websocket = config.transportType == TransportType.WEBSOCKET
            val baseIn = socket.getInputStream()
            val baseOut = socket.getOutputStream()
            val proxy = config.proxyEndpoint

            if (proxy != null) {
                // The TCP (and optional TLS) connection went to the proxy.
                // Open a CONNECT tunnel to the SSH server first; a custom
                // payload doubles as the CONNECT request (HTTP Custom /
                // injector style), otherwise generate a plain CONNECT.
                val connectRequest = if (config.payload.isNotBlank()) {
                    applyRedirectOverrides(
                        renderPayload(config.payload, config),
                        wsPathOverride,
                        wsHostOverride
                    )
                } else {
                    generatedConnectPayload(config)
                }
                socket.soTimeout = CONNECT_TIMEOUT_MS
                try {
                    baseOut.write(connectRequest.toByteArray(Charsets.UTF_8))
                    baseOut.flush()
                    Timber.d("SSH proxy CONNECT sent to ${config.address}:${config.port} via $proxy")
                    val pushback = PushbackInputStream(baseIn, 8192)
                    val connectInfo = readHttpResponses(
                        pushback,
                        if (config.payload.isNotBlank()) {
                            payloadMethods(connectRequest)
                        } else {
                            listOf("CONNECT")
                        }
                    )
                    if (connectInfo.status == 101) {
                        // Payload-nya sendiri yang upgrade WebSocket
                        // (gaya HTTP Custom: dummy request + PATCH/GET
                        // upgrade dipipelined ke server depan), bukan
                        // CONNECT. Stream ini sudah jadi tunnel SSH.
                        return wsStreams(socket, pushback, baseOut)
                    }
                    if (connectInfo.status !in 200..299) {
                        if (connectInfo.status in redirectCodes &&
                            !connectInfo.location.isNullOrBlank()
                        ) {
                            // Front server menjawab CONNECT plain HTTP
                            // dengan 301 ke https://...; createSocket()
                            // mencoba ulang ke Location (TLS utk https).
                            throw RedirectSignal(
                                connectInfo.location,
                                connectInfo.statusLine
                            )
                        }
                        val locationHint = connectInfo.location
                            ?.let { " Location: $it" }.orEmpty()
                        throw IOException(
                            "SSH proxy CONNECT failed " +
                                "(${connectInfo.statusLine.ifBlank { "no HTTP response" }})$locationHint " +
                                "via proxy ${proxy.first}:${proxy.second} " +
                                "to ${config.address}:${config.port}"
                        )
                    }
                    if (!websocket) return pushback to baseOut

                    // WebSocket upgrade inside the CONNECT tunnel. The
                    // payload was already spent as CONNECT, so the upgrade
                    // request is always generated here.
                    val upgrade = defaultWebSocketPayload(config, wsPathOverride, wsHostOverride)
                    baseOut.write(upgrade.toByteArray(Charsets.UTF_8))
                    baseOut.flush()
                    val wsInfo = readHttpResponses(pushback, listOf("GET"))
                    if (wsInfo.status == 101) {
                        return wsStreams(socket, pushback, baseOut)
                    }
                    if (wsInfo.status in redirectCodes && wsInfo.location != null) {
                        throw RedirectSignal(wsInfo.location, wsInfo.statusLine)
                    }
                    throw IOException(
                        "SSH WebSocket upgrade failed " +
                            "(${wsInfo.statusLine.ifBlank { "no HTTP response" }})"
                    )
                } finally {
                    runCatching { socket.soTimeout = 0 }
                }
            }

            val template = config.payload.ifBlank {
                if (websocket) defaultWebSocketPayload(config, wsPathOverride, wsHostOverride) else ""
            }
            if (template.isBlank()) return baseIn to baseOut

            var rendered = renderPayload(template, config)
            if (config.payload.isNotBlank()) {
                rendered = applyRedirectOverrides(rendered, wsPathOverride, wsHostOverride)
            }
            socket.soTimeout = CONNECT_TIMEOUT_MS
            try {
                baseOut.write(rendered.toByteArray(Charsets.UTF_8))
                baseOut.flush()
                Timber.d("SSH payload sent (${rendered.length} bytes, websocket=$websocket)")

                val pushback = PushbackInputStream(baseIn, 8192)
                val info = readHttpResponses(pushback, payloadMethods(rendered))
                Timber.d("SSH payload response: ${info.statusLine}")

                if (websocket) {
                    if (info.status == 101) {
                        return wsStreams(socket, pushback, baseOut)
                    }
                    if (info.status in redirectCodes && info.location != null) {
                        throw RedirectSignal(info.location, info.statusLine)
                    }
                    throw IOException(
                        "SSH WebSocket upgrade failed " +
                            "(${info.statusLine.ifBlank { "no HTTP response" }})"
                    )
                }

                // Raw payload upgrade: any response followed by a live
                // stream is fine. A redirect that closes the connection is
                // worth one reconnect attempt to the new location.
                if (info.status in redirectCodes && info.location != null && info.endedCleanly) {
                    throw RedirectSignal(info.location, info.statusLine)
                }
                return pushback to baseOut
            } finally {
                runCatching { socket.soTimeout = 0 }
            }
        }

        /**
         * On a redirect retry with a custom payload, rewrite the request
         * line path and the first Host header to the redirect target.
         */
        private fun applyRedirectOverrides(
            rendered: String,
            wsPathOverride: String?,
            wsHostOverride: String?
        ): String {
            var out = rendered
            val path = wsPathOverride?.takeIf { it.isNotBlank() }
            val host = wsHostOverride?.takeIf { it.isNotBlank() }
            if (path == null && host == null) return out

            // CONNECT membawa authority target, bukan path/Host: retry
            // setelah redirect cukup mengganti endpoint/TLS di luarnya.
            val firstToken = out.lineSequence().firstOrNull().orEmpty()
                .trimEnd('\r').substringBefore(' ')
            if (firstToken.equals("CONNECT", ignoreCase = true)) return out

            if (path != null) {
                val lineEnd = out.indexOf('\n')
                if (lineEnd >= 0) {
                    val firstLine = out.substring(0, lineEnd).trimEnd('\r')
                    val parts = firstLine.split(' ').toMutableList()
                    if (parts.size >= 2) {
                        parts[1] = path
                        val restStart = if (lineEnd > 0 && out[lineEnd - 1] == '\r') {
                            lineEnd - 1
                        } else {
                            lineEnd
                        }
                        out = parts.joinToString(" ") + out.substring(restStart)
                    }
                }
            }
            if (host != null) {
                val lines = out.split("\r\n")
                val hostIndex = lines.indexOfFirst {
                    it.startsWith("Host:", ignoreCase = true)
                }
                if (hostIndex >= 0) {
                    val rebuilt = lines.toMutableList()
                    rebuilt[hostIndex] = "Host: $host"
                    out = rebuilt.joinToString("\r\n")
                }
            }
            return out
        }

        /**
         * SSH-over-WebSocket injector servers (ws-epro style, as used by
         * HTTP Custom) answer the upgrade with 101 and then speak raw SSH
         * on the same TCP stream -- there is no RFC 6455 framing, and
         * feeding the raw banner into a frame parser garbles the stream
         * so JSch never connects. Genuine WebSocket servers frame every
         * message. Peek at the first bytes (an SSH server speaks first)
         * and only use framing when the bytes really look like a frame.
         */
        private fun wsStreams(
            socket: Socket,
            pushback: PushbackInputStream,
            baseOut: OutputStream
        ): Pair<InputStream, OutputStream> {
            val peek = ByteArray(4)
            var read = 0
            try {
                socket.soTimeout = 3_000
                while (read < peek.size) {
                    val n = pushback.read(peek, read, peek.size - read)
                    if (n == -1) break
                    read += n
                }
            } catch (e: SocketTimeoutException) {
                // Server waits for the client banner: raw stream.
            } finally {
                runCatching { socket.soTimeout = CONNECT_TIMEOUT_MS }
            }
            if (read > 0) pushback.unread(peek, 0, read)
            val first = if (read > 0) peek[0].toInt() and 0xFF else -1
            val framed = first in setOf(0x80, 0x81, 0x82, 0x88, 0x89, 0x8A)
            Timber.d("SSH WS upgrade ok, framed=$framed firstByte=$first")
            if (!framed) return pushback to baseOut
            val wsOut = WebSocketOutputStream(baseOut)
            val wsIn = WebSocketInputStream(pushback) { ping ->
                wsOut.sendControlFrame(0xA, ping)
            }
            return wsIn to wsOut
        }

        /** Metode HTTP dari tiap request dalam payload yang sudah dirender. */
        private fun payloadMethods(rendered: String): List<String> =
            rendered.split("\r\n\r\n", "\n\n")
                .mapNotNull { block ->
                    block.lineSequence().firstOrNull()
                        ?.trim()?.substringBefore(' ')?.uppercase()
                        ?.takeIf { it.isNotBlank() }
                }

        /**
         * Menunggu apakah respons pipelined berikutnya sudah tiba.
         * Payload HTTP Custom sering berisi dummy request + request asli
         * dalam satu kali kirim, jadi respons keduanya menyusul langsung
         * di stream yang sama. Tanpa ini, respons 301 dummy (mis. bug
         * host edukasi) disalahartikan sebagai redirect terminal.
         * Batas tunggu mencegah hang 30 dtk pada redirect beneran
         * (satu request, keep-alive, tidak ada respons lanjutan).
         */
        private fun awaitPipelinedData(pushback: PushbackInputStream): Boolean {
            val deadlineMs = System.currentTimeMillis() + 1_200
            while (System.currentTimeMillis() < deadlineMs) {
                if (runCatching { pushback.available() }.getOrDefault(0) > 0) return true
                Thread.sleep(25)
            }
            return runCatching { pushback.available() }.getOrDefault(0) > 0
        }

        private fun readAsciiLine(input: PushbackInputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
                if (b == '\n'.code) {
                    return out.toString(Charsets.UTF_8.name()).trimEnd('\r')
                }
                out.write(b)
                if (out.size() > MAX_HTTP_HEADER_BYTES) return null
            }
        }

        private fun discardBytes(input: PushbackInputStream, count: Long): Boolean {
            var remaining = count
            val buffer = ByteArray(8192)
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n == -1) return false
                remaining -= n
            }
            return true
        }

        /**
         * Memakan body satu respons HTTP agar respons pipelined berikutnya
         * bisa dibaca. Mengembalikan false bila body tidak bisa dihabiskan
         * (stream dianggap selesai di respons ini).
         */
        private fun consumeResponseBody(
            pushback: PushbackInputStream,
            headerText: String,
            requestMethod: String?,
            status: Int
        ): Boolean {
            // Respons HEAD dan kode tanpa body tidak punya body, walau
            // header Content-Length-nya terisi.
            if (requestMethod.equals("HEAD", ignoreCase = true)) return true
            if (status in 100..199 || status == 204 || status == 304) return true
            // Kepala tunnel CONNECT 2xx: byte berikutnya adalah data
            // tunnel, bukan body HTTP.
            if (requestMethod.equals("CONNECT", ignoreCase = true) && status in 200..299) {
                return true
            }
            val headers = headerText.lineSequence()
                .filter { ':' in it }
                .associate {
                    it.substringBefore(':').trim().lowercase() to
                        it.substringAfter(':').trim().lowercase()
                }
            val maxBodyBytes = 1_000_000L
            return when {
                headers["transfer-encoding"]?.contains("chunked") == true -> {
                    var done = false
                    while (!done) {
                        val sizeLine = readAsciiLine(pushback) ?: return false
                        val size = sizeLine.substringBefore(';').trim()
                            .toLongOrNull(16) ?: return false
                        if (size == 0L) {
                            // Trailers sampai baris kosong.
                            while (true) {
                                val trailer = readAsciiLine(pushback) ?: return false
                                if (trailer.isEmpty()) break
                            }
                            done = true
                        } else {
                            if (size > maxBodyBytes) return false
                            if (!discardBytes(pushback, size)) return false
                            if (readAsciiLine(pushback) == null) return false
                        }
                    }
                    true
                }
                headers["content-length"] != null -> {
                    val length = headers["content-length"]?.toLongOrNull() ?: return false
                    if (length > maxBodyBytes) return false
                    discardBytes(pushback, length)
                }
                headers["connection"]?.contains("close") == true -> {
                    var total = 0L
                    val buffer = ByteArray(8192)
                    while (total <= maxBodyBytes) {
                        val n = pushback.read(buffer)
                        if (n == -1) return true
                        total += n
                    }
                    false
                }
                else -> true
            }
        }

        private fun readHttpResponses(
            pushback: PushbackInputStream,
            requestMethods: List<String> = emptyList()
        ): HttpResponseInfo {
            var status = -1
            var statusLine = ""
            var location: String? = null
            var endedCleanly = false
            var responses = 0
            while (responses < 4) {
                if (responses > 0) {
                    // Respons lanjutan hanya bila payload memang berisi
                    // lebih dari satu request dan jawabannya tiba cepat.
                    // Tidak ada data = respons terakhir yang berdiri
                    // (redirect terminal ditangani pemanggil), jangan
                    // sampai menggantung sampai socket timeout.
                    if (!awaitPipelinedData(pushback)) {
                        endedCleanly = status in redirectCodes
                        break
                    }
                }
                val peek = ByteArray(5)
                var read = 0
                var hitEof = false
                while (read < peek.size) {
                    val n = pushback.read(peek, read, peek.size - read)
                    if (n == -1) {
                        hitEof = true
                        break
                    }
                    read += n
                }
                if (read == 0) {
                    endedCleanly = hitEof
                    break
                }
                val prefix = String(peek, 0, read, Charsets.UTF_8)
                pushback.unread(peek, 0, read)
                if (!prefix.startsWith("HTTP/")) break

                val header = readResponseHeaderBlock(pushback)
                if (header == null) {
                    endedCleanly = true
                    break
                }
                val text = String(header, Charsets.UTF_8)
                statusLine = text.lineSequence().firstOrNull().orEmpty()
                status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
                location = text.lineSequence()
                    .firstOrNull { it.startsWith("Location:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                responses++
                Timber.d("SSH payload response: $statusLine")
                if (status == 101) break
                // Habiskan body respons ini (mis. 301 dummy bug host)
                // lalu loop atas memutuskan apakah ada respons
                // pipelined berikutnya di stream yang sama.
                if (!consumeResponseBody(
                        pushback,
                        text,
                        requestMethods.getOrNull(responses - 1),
                        status
                    )
                ) {
                    break
                }
            }
            return HttpResponseInfo(status, statusLine, location, endedCleanly)
        }

        private fun readResponseHeaderBlock(input: PushbackInputStream): ByteArray? {
            val out = ByteArrayOutputStream()
            var lastFour = 0
            while (true) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toByteArray()
                out.write(b)
                lastFour = (lastFour shl 8) or b
                if (lastFour == 0x0D0A0D0A) return out.toByteArray()
                if (out.size() > MAX_HTTP_HEADER_BYTES) {
                    throw IOException("SSH payload response header too large")
                }
            }
        }
    }

    /** Socket handed to JSch whose streams are the post-upgrade streams. */
    private class StreamSocket(
        private val underlying: Socket,
        private val streamIn: InputStream,
        private val streamOut: OutputStream
    ) : Socket() {

        override fun getInputStream(): InputStream = streamIn

        override fun getOutputStream(): OutputStream = streamOut

        override fun close() {
            runCatching { streamOut.close() }
            runCatching { underlying.close() }
        }

        @Throws(IOException::class)
        override fun setSoTimeout(timeout: Int) {
            underlying.soTimeout = timeout
        }

        @Throws(IOException::class)
        override fun getSoTimeout(): Int = underlying.soTimeout

        override fun isConnected(): Boolean = underlying.isConnected

        override fun isClosed(): Boolean = underlying.isClosed

        override fun getInetAddress(): InetAddress? = underlying.inetAddress

        override fun getLocalAddress(): InetAddress? = underlying.localAddress

        override fun getPort(): Int = underlying.port

        override fun getLocalPort(): Int = underlying.localPort

        override fun setTcpNoDelay(on: Boolean) {
            runCatching { underlying.tcpNoDelay = on }
        }

        override fun getTcpNoDelay(): Boolean =
            runCatching { underlying.tcpNoDelay }.getOrDefault(true)

        override fun setKeepAlive(on: Boolean) {
            runCatching { underlying.keepAlive = on }
        }

        override fun getKeepAlive(): Boolean =
            runCatching { underlying.keepAlive }.getOrDefault(false)

        override fun setReuseAddress(on: Boolean) {
            runCatching { underlying.reuseAddress = on }
        }

        override fun getReuseAddress(): Boolean =
            runCatching { underlying.reuseAddress }.getOrDefault(false)

        override fun shutdownInput() {
            runCatching { underlying.shutdownInput() }
        }

        override fun shutdownOutput() {
            runCatching { underlying.shutdownOutput() }
        }

        override fun isInputShutdown(): Boolean = underlying.isInputShutdown

        override fun isOutputShutdown(): Boolean = underlying.isOutputShutdown

        override fun isBound(): Boolean = underlying.isBound

        override fun getLocalSocketAddress(): SocketAddress? =
            underlying.localSocketAddress

        override fun getRemoteSocketAddress(): SocketAddress? =
            underlying.remoteSocketAddress

        override fun setReceiveBufferSize(size: Int) {
            runCatching { underlying.receiveBufferSize = size }
        }

        override fun getReceiveBufferSize(): Int =
            runCatching { underlying.receiveBufferSize }.getOrDefault(0)

        override fun setSendBufferSize(size: Int) {
            runCatching { underlying.sendBufferSize = size }
        }

        override fun getSendBufferSize(): Int =
            runCatching { underlying.sendBufferSize }.getOrDefault(0)
    }

    /** Client-side WebSocket framing (masked binary frames) over the socket. */
    private class WebSocketOutputStream(private val raw: OutputStream) : OutputStream() {

        private val random = SecureRandom()
        private val single = ByteArray(1)

        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val chunk = minOf(remaining, 16 * 1024)
                sendFrame(0x2, b, offset, chunk)
                offset += chunk
                remaining -= chunk
            }
        }

        override fun flush() {
            raw.flush()
        }

        // Ownership of the raw stream stays with the socket; do not close it here.
        override fun close() = Unit

        fun sendControlFrame(opcode: Int, payload: ByteArray) {
            sendFrame(opcode, payload, 0, payload.size)
        }

        fun sendFrame(opcode: Int, payload: ByteArray, off: Int, len: Int) {
            synchronized(raw) {
                val maskKey = ByteArray(4).also { random.nextBytes(it) }
                val header = ByteArrayOutputStream()
                header.write(0x80 or opcode)
                when {
                    len < 126 -> header.write(0x80 or len)
                    len <= 0xFFFF -> {
                        header.write(0x80 or 126)
                        header.write((len ushr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        for (shift in 56 downTo 0 step 8) {
                            header.write(((len.toLong() ushr shift) and 0xFF).toInt())
                        }
                    }
                }
                header.write(maskKey)
                raw.write(header.toByteArray())

                val masked = ByteArray(len)
                for (i in 0 until len) {
                    masked[i] = (payload[off + i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
                raw.write(masked)
                raw.flush()
            }
        }
    }

    /** Parses server WebSocket frames into a plain byte stream. */
    private class WebSocketInputStream(
        private val raw: InputStream,
        private val onPing: (ByteArray) -> Unit
    ) : InputStream() {

        private var frameBuffer = ByteArray(0)
        private var framePos = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (framePos >= frameBuffer.size) {
                if (!readNextDataFrame()) return -1
            }
            val n = minOf(len, frameBuffer.size - framePos)
            frameBuffer.copyInto(b, off, framePos, framePos + n)
            framePos += n
            return n
        }

        private fun readNextDataFrame(): Boolean {
            while (true) {
                val b0 = raw.read()
                if (b0 == -1) return false
                val b1 = raw.read()
                if (b1 == -1) return false
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()
                if (payloadLen == 126L) {
                    val hi = raw.read()
                    val lo = raw.read()
                    if (hi < 0 || lo < 0) return false
                    payloadLen = ((hi shl 8) or lo).toLong()
                } else if (payloadLen == 127L) {
                    var value = 0L
                    repeat(8) {
                        val x = raw.read()
                        if (x < 0) return false
                        value = (value shl 8) or x.toLong()
                    }
                    payloadLen = value
                }
                val maskKey = if (masked) {
                    ByteArray(4).also { readFullyStatic(raw, it) }
                } else {
                    null
                }
                if (payloadLen > MAX_WS_FRAME_BYTES) {
                    throw IOException("WebSocket frame too large: $payloadLen")
                }
                val payload = ByteArray(payloadLen.toInt())
                if (payloadLen > 0) readFullyStatic(raw, payload)
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x9 -> runCatching { onPing(payload) } // ping -> pong, keep reading
                    0xA -> Unit // pong, ignore
                    0x8 -> return false // close
                    0x0, 0x1, 0x2 -> {
                        frameBuffer = payload
                        framePos = 0
                        return true
                    }
                    else -> Unit // unknown opcode, ignore frame
                }
            }
        }

        companion object {
            private fun readFullyStatic(input: InputStream, buffer: ByteArray) {
                var total = 0
                while (total < buffer.size) {
                    val n = input.read(buffer, total, buffer.size - total)
                    if (n == -1) throw EOFException("Unexpected end of WebSocket stream")
                    total += n
                }
            }
        }
    }
}
