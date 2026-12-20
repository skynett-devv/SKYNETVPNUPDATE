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
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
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

    private val daemonThreadFactory = ThreadFactory { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    fun initialize(protect: ((Socket) -> Boolean)? = null) {
        if (protect != null) protectSocket = protect
    }

    fun start(config: VPNConfig): Boolean {
        stop()
        return try {
            val exec = Executors.newCachedThreadPool(daemonThreadFactory)
            executor = exec

            var ses: Session? = null
            var lastConnectError: Throwable? = null
            repeat(2) { attempt ->
                try {
                    ses = connectSession(config)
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
        ses.setUserInfo(PasswordUserInfo(config.password))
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
    private class PasswordUserInfo(private val password: String) : UserInfo, UIKeyboardInteractive {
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
        ): Array<String> = Array(prompt?.size ?: 0) { password }

        override fun showMessage(message: String?) = Unit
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
            .replace("[host]", config.address)
            .replace("[port]", config.port.toString())
            .replace("[sni]", sni)
            .replace("[protocol]", protocol)
            .replace("[crlf]", "\r\n")
            .replace("[lf]", "\n")
    }

    private fun defaultWebSocketPayload(config: VPNConfig): String {
        val rawPath = config.path.ifBlank { "/" }
        val path = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        val hostHeader = config.host.ifBlank { effectiveSni(config, config.address) }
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

    private class SshSocketFactory(
        private val config: VPNConfig,
        private val protect: ((Socket) -> Boolean)?
    ) : SocketFactory {

        override fun createSocket(host: String, port: Int): Socket {
            val raw = Socket()
            raw.tcpNoDelay = true
            protect?.invoke(raw)?.let { protected ->
                if (!protected) Timber.w("VpnService.protect() returned false for SSH socket")
            }
            raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

            var socket: Socket = raw
            if (config.security == SecurityType.TLS) {
                socket = wrapTls(raw, host, port)
            }
            val (finalIn, finalOut) = exchangePayload(socket)
            return StreamSocket(socket, finalIn, finalOut)
        }

        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()

        private fun wrapTls(raw: Socket, host: String, port: Int): Socket {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
            val sni = effectiveSni(config, host)
            if (sni.isNotBlank() && !isIpLiteral(sni)) {
                val params = ssl.sslParameters
                params.serverNames = listOf(SNIHostName(sni))
                params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
            }
            ssl.soTimeout = CONNECT_TIMEOUT_MS
            ssl.startHandshake()
            ssl.soTimeout = 0
            Timber.i("SSH TLS handshake ok (SNI=$sni)")
            return ssl
        }

        private fun exchangePayload(socket: Socket): Pair<InputStream, OutputStream> {
            val websocket = config.transportType == TransportType.WEBSOCKET
            val template = config.payload.ifBlank {
                if (websocket) defaultWebSocketPayload(config) else ""
            }
            val baseIn = socket.getInputStream()
            val baseOut = socket.getOutputStream()
            if (template.isBlank()) return baseIn to baseOut

            val rendered = renderPayload(template, config)
            socket.soTimeout = CONNECT_TIMEOUT_MS
            try {
                baseOut.write(rendered.toByteArray(Charsets.UTF_8))
                baseOut.flush()
                Timber.d("SSH payload sent (${rendered.length} bytes, websocket=$websocket)")

                val pushback = PushbackInputStream(baseIn, 8192)
                var status = -1
                var statusLine = ""
                var responses = 0
                while (responses < 4) {
                    val peek = ByteArray(5)
                    var read = 0
                    while (read < peek.size) {
                        val n = pushback.read(peek, read, peek.size - read)
                        if (n == -1) break
                        read += n
                    }
                    if (read == 0) break
                    val prefix = String(peek, 0, read, Charsets.UTF_8)
                    pushback.unread(peek, 0, read)
                    if (!prefix.startsWith("HTTP/")) break

                    val header = readResponseHeaderBlock(pushback) ?: break
                    val text = String(header, Charsets.UTF_8)
                    statusLine = text.lineSequence().firstOrNull().orEmpty()
                    status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
                    responses++
                    Timber.d("SSH payload response: $statusLine")
                    if (status == 101) break
                    // Pipelined dummy request in the payload (e.g. CF-RAY
                    // trick): another HTTP response may follow before the
                    // upgraded stream starts.
                }

                if (websocket && status != 101) {
                    throw IOException(
                        "SSH WebSocket upgrade failed (${statusLine.ifBlank { "no HTTP response" }})"
                    )
                }

                return if (websocket) {
                    val wsOut = WebSocketOutputStream(baseOut)
                    val wsIn = WebSocketInputStream(pushback) { ping ->
                        wsOut.sendControlFrame(0xA, ping)
                    }
                    wsIn to wsOut
                } else {
                    pushback to baseOut
                }
            } finally {
                runCatching { socket.soTimeout = 0 }
            }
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
