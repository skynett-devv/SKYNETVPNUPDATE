package com.skyvpn.app.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import com.skyvpn.app.SkyVPNApp
import com.skyvpn.app.core.DnsttCoreManager
import com.skyvpn.app.core.OneRing
import com.skyvpn.app.core.SshCoreManager
import com.skyvpn.app.core.TUNManager
import com.skyvpn.app.core.XrayCoreManager
import com.skyvpn.app.domain.model.ConnectionState
import com.skyvpn.app.domain.model.ConnectionStatus
import com.skyvpn.app.domain.model.VPNConfig
import com.skyvpn.app.domain.repository.ConnectionStateRepository
import com.skyvpn.app.domain.repository.SettingsRepository
import com.skyvpn.app.domain.repository.VPNConfigRepository
import com.skyvpn.app.domain.repository.VPNLogRepository
import com.skyvpn.app.domain.model.VPNLog
import com.skyvpn.app.domain.model.LogLevel
import com.skyvpn.app.presentation.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@AndroidEntryPoint
class SkyVPNService : VpnService() {

    @Inject lateinit var configRepository: VPNConfigRepository
    @Inject lateinit var logRepository: VPNLogRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var reconnectManager: AutoReconnectManager
    @Inject lateinit var connectionStateRepository: ConnectionStateRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val binder = LocalBinder()

    private var vpnInterface: ParcelFileDescriptor? = null
    private var connectJob: Job? = null
    private var statsJob: Job? = null
    private var coreWatchJob: Job? = null
    private var autoPingJob: Job? = null
    private var healthWatchJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentConfigId: Long = -1
    private var statsBaseRx: Long = 0
    private var statsBaseTx: Long = 0
    private var lastRx: Long = 0
    private var lastTx: Long = 0
    private var isDestroyed = false
    private val disconnectMutex = Mutex()
    private val reconnectInProgress = AtomicBoolean(false)

    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState

    inner class LocalBinder : Binder() {
        fun getService(): SkyVPNService = this@SkyVPNService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        XrayCoreManager.initialize(this)
        DnsttCoreManager.initialize(this)
        SshCoreManager.initialize { socket -> protect(socket) }
        TUNManager.initialize(this)
        reconnectManager.bindService(this)
        Timber.i("VPN Service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            return START_NOT_STICKY
        }

        runCatching {
            when (intent.action) {
                ACTION_CONNECT -> {
                    val configId = intent.getLongExtra(EXTRA_CONFIG_ID, -1)
                    if (configId > 0) {
                        startConnect(configId)
                    } else {
                        Timber.w("Ignoring connect request without valid config id")
                    }
                }
                ACTION_DISCONNECT -> {
                    connectJob?.cancel()
                    launchSafely("disconnect") { disconnect(stopSelfWhenDone = false) }
                }
                ACTION_RECONNECT -> {
                    launchSafely("reconnect") { reconnect() }
                }
                ACTION_AUTO_CONNECT -> {
                    Timber.i("Ignoring auto-connect request in manual-safe mode")
                }
                else -> {
                    Timber.w("Ignoring unknown service action: ${intent.action}")
                }
            }
        }.onFailure {
            Timber.e(it, "Failed to handle service action: ${intent.action}")
        }
        return START_STICKY
    }

    private fun startConnect(configId: Long) {
        connectJob?.cancel()
        val newJob = launchSafely("connect") {
            try {
                connect(configId)
            } catch (e: CancellationException) {
                addLogSafely(LogLevel.INFO, "Service", "Connect cancelled")
            } catch (e: Throwable) {
                Timber.e(e, "Unexpected connect failure")
                publishState(_connectionState.value.copy(
                    status = ConnectionStatus.ERROR,
                    errorMessage = e.message ?: "Unexpected connect failure"
                ))
                addLogSafely(LogLevel.ERROR, "Service", "Unexpected connect failure: ${e.message}")
                cleanupVpnResources()
            }
        }
        connectJob = newJob
        newJob.invokeOnCompletion {
            if (connectJob == newJob) {
                connectJob = null
            }
        }
    }

    private fun launchSafely(name: String, block: suspend () -> Unit): Job {
        return serviceScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                Timber.i("Service job cancelled: $name")
            } catch (e: Throwable) {
                Timber.e(e, "Service job failed: $name")
                runCatching {
                    publishState(_connectionState.value.copy(
                        status = ConnectionStatus.ERROR,
                        errorMessage = e.message ?: "Service job failed: $name"
                    ))
                }
                runCatching {
                    addLogSafely(LogLevel.ERROR, "Service", "Service job failed: $name - ${e.message}")
                }
                runCatching {
                    cleanupVpnResources()
                }
            }
        }
    }

    private suspend fun connect(configId: Long) {
        if (_connectionState.value.status == ConnectionStatus.CONNECTED) {
            disconnect(stopSelfWhenDone = false)
        }

        acquireWakeLock()
        publishState(_connectionState.value.copy(status = ConnectionStatus.CONNECTING))
        addLog(LogLevel.INFO, "Service", "Connecting to server...")
        startForeground(SkyVPNApp.VPN_NOTIFICATION_ID, createNotification("Connecting..."))

        val config = configRepository.getConfigById(configId)
        if (config == null) {
            publishState(_connectionState.value.copy(
                status = ConnectionStatus.ERROR,
                errorMessage = "Config not found"
            ))
            addLog(LogLevel.ERROR, "Service", "Config not found for id: $configId")
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }

        val configError = config.validationError()
        if (configError != null) {
            publishState(_connectionState.value.copy(
                status = ConnectionStatus.ERROR,
                errorMessage = configError
            ))
            addLog(LogLevel.ERROR, "Service", configError)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }

        currentConfigId = configId
        settingsRepository.setLastUsedConfigId(configId)

        val settings = settingsRepository.getSettings().first()
        if (!settings.enableIPv4 && !settings.enableIPv6) {
            publishState(_connectionState.value.copy(
                status = ConnectionStatus.ERROR,
                errorMessage = "IPv4 or IPv6 must be enabled"
            ))
            addLog(LogLevel.ERROR, "Service", "IPv4 or IPv6 must be enabled")
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }

        val isSsh = config.isSsh

        var effectiveConfig = config
        if (config.hasSlowDns) {
            if (DnsttCoreManager.hasBinary()) {
                val slowDnsStarted = DnsttCoreManager.start(
                    nsDomain = config.slowdnsNs,
                    pubKeyHex = config.slowdnsKey,
                    dnsRemote = config.dnsRemote
                )
                if (slowDnsStarted) {
                    effectiveConfig = config.copy(
                        address = DnsttCoreManager.LOCAL_HOST,
                        port = DnsttCoreManager.LOCAL_FORWARD_PORT
                    )
                    addLog(LogLevel.INFO, "SlowDNS", "SlowDNS tunnel active via ${config.slowdnsNs}; Xray outbound dials local dnstt-client")
                } else {
                    addLog(LogLevel.ERROR, "SlowDNS", "SlowDNS failed to start: ${DnsttCoreManager.getLastError()}; falling back to direct Xray")
                }
            } else {
                addLog(LogLevel.WARN, "SlowDNS", "Config carries SlowDNS fields but dnstt-client binary is missing; falling back to direct Xray")
            }
        }

        if (isSsh) {
            addLog(
                LogLevel.INFO, "SSH",
                "Connecting SSH to ${config.address}:${config.port} " +
                    "(${config.transportType.name} + ${config.security.name})..."
            )
            val sshStarted = SshCoreManager.start(effectiveConfig)
            if (!sshStarted) {
                val errorMessage = SshCoreManager.getLastError() ?: "Failed to start SSH core"
                publishState(_connectionState.value.copy(
                    status = ConnectionStatus.ERROR,
                    errorMessage = errorMessage
                ))
                addLog(LogLevel.ERROR, "SSH", errorMessage)
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                return
            }
            addLog(LogLevel.INFO, "SSH", "SSH connected, local SOCKS ${SshCoreManager.LOCAL_SOCKS_HOST}:${SshCoreManager.LOCAL_SOCKS_PORT}")
            if (settings.showSshBanner) SshCoreManager.getServerBanner()?.let { raw ->
                val bannerText = raw
                    .replace(Regex("(?i)<br\\s*/?>"), "\n")
                    .replace(Regex("<[^>]+>"), "")
                    .replace("&nbsp;", " ").replace("&amp;", "&")
                    .lines().map { it.trim() }.filter { it.isNotEmpty() }
                    .joinToString("\n")
                if (bannerText.isNotBlank()) {
                    addLog(LogLevel.INFO, "Banner", bannerText)
                }
            }
        }

        val xrayConfig = if (isSsh) {
            ""
        } else {
            addLog(LogLevel.DEBUG, "Xray", "Config generated for ${effectiveConfig.address}:${effectiveConfig.port}")
            XrayCoreManager.generateXrayConfig(effectiveConfig)
        }

        val builder = Builder()
            .setSession("SkynetVPN")
            .setMtu(settings.mtu)
            .addDnsServer(config.dnsRemote)

        if (settings.enableIPv4) {
            builder.addAddress("10.10.10.1", 30)
            builder.addRoute("0.0.0.0", 0)
        }

        if (settings.enableIPv6) {
            builder.addAddress("fd00::1", 126)
            builder.addRoute("::", 0)
        }

        if (settings.bypassLAN) {
            builder.addRoute("10.0.0.0", 8)
            builder.addRoute("172.16.0.0", 12)
            builder.addRoute("192.168.0.0", 16)
        }

        if (settings.perAppVPN && settings.selectedApps.isNotEmpty()) {
            settings.selectedApps.filterNot { it == packageName }.forEach { pkg ->
                try {
                    builder.addAllowedApplication(pkg)
                } catch (e: Exception) {
                    Timber.w("Failed to add app: $pkg")
                }
            }
        } else {
            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Timber.w(e, "Failed to exclude SkynetVPN from VPN routing")
            }
        }

        try {
            vpnInterface = builder.establish()
        } catch (e: Exception) {
            Timber.e(e, "Failed to establish VPN")
            publishState(_connectionState.value.copy(
                status = ConnectionStatus.ERROR,
                errorMessage = e.message
            ))
            addLog(LogLevel.ERROR, "Service", "Failed to establish: ${e.message}")
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }

        val localSocksHost: String
        val localSocksPort: Int
        if (isSsh) {
            // SSH core already started above; TUN forwards into its SOCKS.
            localSocksHost = SshCoreManager.LOCAL_SOCKS_HOST
            localSocksPort = SshCoreManager.LOCAL_SOCKS_PORT
        } else {
            val xrayStarted = XrayCoreManager.start(effectiveConfig, xrayConfig)
            if (!xrayStarted) {
                val errorMessage = XrayCoreManager.getLastError() ?: "Failed to start Xray core"
                publishState(_connectionState.value.copy(
                    status = ConnectionStatus.ERROR,
                    errorMessage = errorMessage
                ))
                addLog(LogLevel.ERROR, "Xray", errorMessage)
                stopVpn()
                return
            }
            localSocksHost = XrayCoreManager.LOCAL_SOCKS_HOST
            localSocksPort = XrayCoreManager.LOCAL_SOCKS_PORT
        }

        val tunStarted = TUNManager.start(
            vpnInterface = vpnInterface!!,
            socksHost = localSocksHost,
            socksPort = localSocksPort
        )
        if (!tunStarted) {
            val errorMessage = TUNManager.getLastError() ?: "Failed to start tun2socks"
            publishState(_connectionState.value.copy(
                status = ConnectionStatus.ERROR,
                errorMessage = errorMessage
            ))
            addLog(LogLevel.ERROR, "TUN", errorMessage)
            stopVpn()
            return
        }

        publishState(_connectionState.value.copy(
            status = ConnectionStatus.CONNECTING,
            activeConfig = config,
            errorMessage = "Checking internet through config..."
        ))
        startForeground(SkyVPNApp.VPN_NOTIFICATION_ID, createNotification("Checking config connection..."))

        val health = verifyConfigConnection(localSocksPort, slowDns = config.hasSlowDns)
        if (health.wasCancelled) {
            cleanupVpnResources()
            publishState(ConnectionState())
            return
        }
        if (!health.isConnected) {
            val errorMessage = health.message
            publishState(_connectionState.value.copy(
                status = ConnectionStatus.ERROR,
                activeConfig = config,
                errorMessage = errorMessage
            ))
            addLog(LogLevel.ERROR, "Health", errorMessage)
            cleanupVpnResources()
            return
        }

        publishState(_connectionState.value.copy(
            status = ConnectionStatus.CONNECTED,
            activeConfig = config,
            ping = health.latencyMs,
            errorMessage = null
        ))

        addLog(LogLevel.INFO, "Service", "Connected to ${config.name} (${config.address}:${config.port}), internet OK ${health.latencyMs}ms")

        startForeground(SkyVPNApp.VPN_NOTIFICATION_ID, createNotification("Connected to ${config.name}"))
        if (settingsRepository.getAutoReconnect()) {
            reconnectManager.startMonitoring()
            // Deteksi tunnel mati diam-diam (mis. NAT XL memutus jalur One
            // Ring saat lama idle): core masih hidup dan status CONNECTED,
            // jadi Auto Reconnect biasa tidak pernah terpicu dan pengguna
            // harus mode pesawat. Health watch mengecek internet lewat
            // tunnel berkala; gagal beberapa kali berturut-turut baru
            // reconnect paksa membuat koneksi baru.
            if (!config.hasSlowDns) startHealthWatch(localSocksPort)
        }
        reconnectManager.onConnectionEstablished()
        startStatsMonitoring()
        startCoreWatch()
        if (settings.autoPingLog) startAutoPing(localSocksPort)
    }

    private suspend fun disconnect(stopSelfWhenDone: Boolean = false) {
        disconnectMutex.withLock {
            val hadActiveResources = hasActiveVpnResources()
            if (hadActiveResources) {
                publishState(_connectionState.value.copy(status = ConnectionStatus.DISCONNECTING))
                addLogSafely(LogLevel.INFO, "Service", "Disconnecting...")
            }

            cleanupVpnResources()

            publishState(ConnectionState())
            if (hadActiveResources) {
                addLogSafely(LogLevel.INFO, "Service", "Disconnected")
            }

            if (stopSelfWhenDone && !isDestroyed) {
                Timber.i("Disconnect requested service stop, keeping app process alive")
            }
        }
    }

    private suspend fun reconnect() {
        if (currentConfigId <= 0) return
        // Satu reconnect saja pada satu waktu. Tes HP 2026-12-28 21:29:
        // loop retry lama memicu reconnect baru tiap ~6 detik padahal
        // internet-check reconnect sebelumnya butuh ~30 detik, jadi
        // percobaan saling menimpa (attempt 3) dan tunnel tidak pernah
        // selesai dibangun; pengguna tetap harus mode pesawat.
        if (!reconnectInProgress.compareAndSet(false, true)) {
            addLog(LogLevel.WARN, "Service", "Reconnect masih berjalan, pemicu baru diabaikan")
            return
        }
        try {
            cleanupVpnResources()
            // Jeda supaya socket/jalur lama benar-benar tertutup sebelum
            // koneksi baru dibuat ke host yang sama.
            delay(2500)

            val reconnectState = _connectionState.value.copy(
                status = ConnectionStatus.RECONNECTING,
                reconnectCount = _connectionState.value.reconnectCount + 1
            )
            publishState(reconnectState)
            addLog(LogLevel.WARN, "Service", "Reconnecting (attempt ${reconnectState.reconnectCount})...")

            connect(currentConfigId)
        } finally {
            reconnectInProgress.set(false)
        }
    }

    private fun startStatsMonitoring() {
        statsJob?.cancel()
        statsBaseRx = normalizedTrafficBytes(TrafficStats.getUidRxBytes(Process.myUid()))
        statsBaseTx = normalizedTrafficBytes(TrafficStats.getUidTxBytes(Process.myUid()))
        lastRx = statsBaseRx
        lastTx = statsBaseTx
        statsJob = launchSafely("stats") {
            while (true) {
                delay(1000)
                val state = _connectionState.value
                if (state.status == ConnectionStatus.CONNECTED) {
                    val rx = normalizedTrafficBytes(TrafficStats.getUidRxBytes(Process.myUid()))
                    val tx = normalizedTrafficBytes(TrafficStats.getUidTxBytes(Process.myUid()))
                    publishState(state.copy(
                        uptime = state.uptime + 1000,
                        downloadBytes = (rx - statsBaseRx).coerceAtLeast(0),
                        uploadBytes = (tx - statsBaseTx).coerceAtLeast(0),
                        downloadSpeed = (rx - lastRx).coerceAtLeast(0),
                        uploadSpeed = (tx - lastTx).coerceAtLeast(0)
                    ))
                    lastRx = rx
                    lastTx = tx
                }
            }
        }
    }

    private fun stopStatsMonitoring() {
        statsJob?.cancel()
        statsJob = null
    }

    private fun startCoreWatch() {
        coreWatchJob?.cancel()
        coreWatchJob = launchSafely("core-watch") {
            while (true) {
                delay(3000)
                if (_connectionState.value.status == ConnectionStatus.CONNECTED &&
                    !(XrayCoreManager.isProcessAlive() || SshCoreManager.isSessionAlive())
                ) {
                    addLog(LogLevel.ERROR, "Core", "Upstream core stopped unexpectedly")
                    reconnectManager.onConnectionLost()
                    break
                }
            }
        }
    }

    private fun stopCoreWatch() {
        coreWatchJob?.cancel()
        coreWatchJob = null
    }

    /**
     * Cek internet lewat tunnel tiap 20 detik selama CONNECTED.
     * Satu siklus gagal hanya dihitung bila dua URL cek sama-sama gagal.
     * Reconnect dipicu bila 2 siklus gagal berturut-turut ATAU 3 gagal
     * dalam 5 siklus terakhir: tunnel setengah mati yang probe-nya
     * sesekali lolos tidak lagi mereset hitungan seperti versi 1.0.13
     * (bukti tes HP 2026-12-28: gagal 1/3, 2/3, reset, 1/3, 2/3,
     * tidak pernah reconnect). Probe yang lolos tapi sangat lambat
     * (>= 3 detik) dihitung gagal, karena internet pengguna praktis
     * mati pada ping sebesar itu. Probe berkala ini sekaligus menjaga
     * jalur NAT operator tetap hidup saat idle. Hanya jalan bila Auto
     * Reconnect menyala; dimatikan saat disconnect/cleanup.
     */
    private fun startHealthWatch(socksPort: Int) {
        healthWatchJob?.cancel()
        healthWatchJob = launchSafely("health-watch") {
            var consecutiveFailures = 0
            // Riwayat 5 siklus terakhir (true = gagal). Satu keberhasilan
            // tidak menghapus riwayat gagal sebelumnya.
            val recentResults = ArrayDeque<Boolean>()
            while (true) {
                delay(HEALTH_CHECK_INTERVAL_MS)
                if (_connectionState.value.status != ConnectionStatus.CONNECTED) break
                if (!settingsRepository.getAutoReconnect()) break
                // Tanpa jaringan fisik (mode pesawat / sinyal hilang total)
                // probe pasti gagal dan reconnect tidak ada gunanya; jangan
                // hitung sebagai tunnel mati, dan mulai bersih sesudah
                // jaringan fisik kembali.
                if (!hasPhysicalNetwork()) {
                    consecutiveFailures = 0
                    recentResults.clear()
                    continue
                }
                var result = checkUrlThroughLocalProxy(
                    "https://connectivitycheck.gstatic.com/generate_204", socksPort,
                    timeoutMs = HEALTH_PROBE_TIMEOUT_MS
                )
                if (!result.isConnected &&
                    _connectionState.value.status == ConnectionStatus.CONNECTED
                ) {
                    result = checkUrlThroughLocalProxy(
                        "https://cp.cloudflare.com/generate_204", socksPort,
                        timeoutMs = HEALTH_PROBE_TIMEOUT_MS
                    )
                }
                if (_connectionState.value.status != ConnectionStatus.CONNECTED) break
                val tooSlow = result.isConnected &&
                    result.latencyMs >= HEALTH_SLOW_LATENCY_MS
                val failed = !result.isConnected || tooSlow
                recentResults.addLast(failed)
                while (recentResults.size > HEALTH_WINDOW_SIZE) {
                    recentResults.removeFirst()
                }
                val failuresInWindow = recentResults.count { it }
                if (!failed) {
                    if (consecutiveFailures > 0) {
                        addLog(
                            LogLevel.INFO, "HealthWatch",
                            "Cek tunnel lolos lagi (${result.latencyMs} ms), " +
                                "riwayat gagal $failuresInWindow/${recentResults.size} siklus terakhir tetap dihitung"
                        )
                    }
                    consecutiveFailures = 0
                    publishState(_connectionState.value.copy(ping = result.latencyMs))
                } else {
                    consecutiveFailures++
                    val reason = if (tooSlow) {
                        "ping terlalu tinggi ${result.latencyMs} ms"
                    } else {
                        result.message
                    }
                    addLog(
                        LogLevel.WARN, "HealthWatch",
                        "Cek tunnel gagal (berturut $consecutiveFailures, " +
                            "$failuresInWindow gagal dari ${recentResults.size} siklus terakhir): $reason"
                    )
                    if (consecutiveFailures >= HEALTH_MAX_CONSECUTIVE_FAILURES ||
                        failuresInWindow >= HEALTH_MAX_FAILURES_IN_WINDOW
                    ) {
                        addLog(
                            LogLevel.ERROR, "HealthWatch",
                            "Tunnel mati/setengah mati terdeteksi " +
                                "(berturut $consecutiveFailures, $failuresInWindow gagal dari " +
                                "${recentResults.size} siklus terakhir), reconnect otomatis membuat koneksi baru"
                        )
                        reconnectManager.onConnectionLost()
                        break
                    }
                }
            }
        }
    }

    private fun stopHealthWatch() {
        healthWatchJob?.cancel()
        healthWatchJob = null
    }

    /** Ada jaringan fisik (seluler/WiFi/ethernet) di luar tunnel VPN? */
    private fun hasPhysicalNetwork(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.any { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        } catch (e: Exception) {
            // Bila cek jaringan gagal, anggap ada supaya health watch tetap jalan.
            true
        }
    }

    /** Auto ping berkala: hasil ping tampil di log selama terhubung. */
    private fun startAutoPing(socksPort: Int) {
        autoPingJob?.cancel()
        autoPingJob = launchSafely("auto-ping") {
            while (true) {
                delay(10000)
                if (_connectionState.value.status != ConnectionStatus.CONNECTED) break
                val result = checkUrlThroughLocalProxy(
                    "https://connectivitycheck.gstatic.com/generate_204", socksPort
                )
                if (_connectionState.value.status != ConnectionStatus.CONNECTED) break
                if (result.isConnected) {
                    publishState(_connectionState.value.copy(ping = result.latencyMs))
                    addLog(LogLevel.INFO, "AutoPing", "Ping: ${result.latencyMs} ms")
                } else {
                    addLog(LogLevel.WARN, "AutoPing", "Ping timeout / gagal: ${result.message}")
                }
            }
        }
    }

    private fun stopAutoPing() {
        autoPingJob?.cancel()
        autoPingJob = null
    }

    private suspend fun verifyConfigConnection(
        socksPort: Int = XrayCoreManager.LOCAL_SOCKS_PORT,
        slowDns: Boolean = false
    ): ConnectionHealth {
        // Tunnel SlowDNS lambat membangun sesi (ping 700-3500ms): beri waktu
        // lebih panjang supaya internet-check tidak timeout padahal konek.
        delay(if (slowDns) 2500 else 800)
        val testUrls = listOf(
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://cp.cloudflare.com/generate_204",
            "https://example.com"
        )
        var lastError = "Internet check failed"

        repeat(if (slowDns) 3 else 2) { attempt ->
            for (url in testUrls) {
                val result = checkUrlThroughLocalProxy(url, socksPort, slowDns)
                if (result.isConnected) return result
                lastError = result.message
            }
            delay(if (slowDns) 2000 else 1000)
        }

        return ConnectionHealth(
            isConnected = false,
            latencyMs = -1,
            message = "Config connected to tunnel, but internet check failed. Server, credentials, TLS/SNI, payload, or network setting may be wrong. Last error: $lastError"
        )
    }

    private suspend fun checkUrlThroughLocalProxy(
        url: String,
        socksPort: Int,
        slowDns: Boolean = false,
        timeoutMs: Int? = null
    ): ConnectionHealth = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        // Probe through the same SOCKS path the TUN uses, so an SSH config
        // is verified exactly the way app traffic will flow.
        val proxy = Proxy(
            Proxy.Type.SOCKS,
            InetSocketAddress(XrayCoreManager.LOCAL_SOCKS_HOST, socksPort)
        )

        try {
            val connection = (URL(url).openConnection(proxy) as HttpURLConnection).apply {
                connectTimeout = timeoutMs ?: if (slowDns) 15000 else 3500
                readTimeout = timeoutMs ?: if (slowDns) 15000 else 3500
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", "SkynetVPN/1.0")
                setRequestProperty("Connection", "close")
            }
            val code = connection.responseCode
            runCatching {
                if (code >= 400) connection.errorStream?.close() else connection.inputStream?.close()
            }
            connection.disconnect()

            val elapsed = System.currentTimeMillis() - start
            if (code in 200..399) {
                ConnectionHealth(true, elapsed, "Internet OK")
            } else {
                ConnectionHealth(false, -1, "$url returned HTTP $code")
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                return@withContext ConnectionHealth(
                    isConnected = false,
                    latencyMs = -1,
                    message = "Connection check cancelled",
                    wasCancelled = true
                )
            }
            Timber.d(e, "Health check failed for $url")
            ConnectionHealth(false, -1, e.message ?: "Failed to reach $url")
        }
    }

    private suspend fun addLog(level: LogLevel, tag: String, message: String) {
        logRepository.insertLog(VPNLog(level = level, tag = tag, message = message))
        Timber.log(when (level) {
            LogLevel.DEBUG -> android.util.Log.DEBUG
            LogLevel.INFO -> android.util.Log.INFO
            LogLevel.WARN -> android.util.Log.WARN
            LogLevel.ERROR -> android.util.Log.ERROR
        }, "SkynetVPN/$tag", message)
    }

    private suspend fun addLogSafely(level: LogLevel, tag: String, message: String) {
        runCatching {
            addLog(level, tag, message)
        }.onFailure {
            Timber.w(it, "Failed to write VPN log")
        }
    }

    private fun publishState(state: ConnectionState) {
        val statusChanged = _connectionState.value.status != state.status
        _connectionState.value = state
        connectionStateRepository.update(state)
        if (statusChanged) {
            SkyTileService.requestUpdate(this)
        }
    }

    private data class ConnectionHealth(
        val isConnected: Boolean,
        val latencyMs: Long,
        val message: String,
        val wasCancelled: Boolean = false
    )

    override fun onRevoke() {
        super.onRevoke()
        connectJob?.cancel()
        launchSafely("revoke-disconnect") { disconnect(stopSelfWhenDone = false) }
    }

    override fun onDestroy() {
        isDestroyed = true
        runCatching { reconnectManager.stopMonitoring() }
        runCatching { reconnectManager.unbindService() }
        runCatching { connectJob?.cancel() }
        runCatching { cleanupVpnResources() }
        runCatching { publishState(ConnectionState()) }
        runCatching { serviceScope.cancel() }
        super.onDestroy()
    }

    private fun stopVpn() {
        cleanupVpnResources()
    }

    private fun cleanupVpnResources() {
        stopStatsMonitoring()
        stopCoreWatch()
        stopAutoPing()
        stopHealthWatch()
        reconnectManager.stopMonitoring()
        try {
            TUNManager.stop()
            XrayCoreManager.stop()
            SshCoreManager.stop()
            DnsttCoreManager.stop()
            runCatching {
                vpnInterface?.close()
            }.onFailure {
                Timber.w(it, "Failed to close VPN interface")
            }
            vpnInterface = null
            runCatching {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }.onFailure {
                Timber.w(it, "Failed to stop foreground notification")
            }
            releaseWakeLock()
        } catch (e: Exception) {
            Timber.e(e, "Error stopping VPN")
        }
    }

    private fun hasActiveVpnResources(): Boolean {
        val status = _connectionState.value.status
        return status != ConnectionStatus.DISCONNECTED ||
            vpnInterface != null ||
            TUNManager.isTunActive() ||
            XrayCoreManager.isRunning.value ||
            SshCoreManager.isRunning.value ||
            DnsttCoreManager.isRunning.value
    }

    private fun VPNConfig.validationError(): String? {
        if (address.isBlank()) return "Config server address is empty"
        if (port !in 1..65535) return "Config server port is invalid"
        if (!isSsh && OneRing.isOneRing(sni)) {
            if (OneRing.parse(sni) == null) {
                return "Config OneRing SNI is invalid (expected onering:<origin>:<cover>)"
            }
            if (transportType != com.skyvpn.app.domain.model.TransportType.WEBSOCKET) {
                return "Config OneRing requires WebSocket transport"
            }
            if (security != com.skyvpn.app.domain.model.SecurityType.TLS) {
                return "Config OneRing requires TLS security"
            }
        }
        return when (protocol) {
            com.skyvpn.app.domain.model.VPNProtocol.VMESS,
            com.skyvpn.app.domain.model.VPNProtocol.VLESS ->
                if (uuid.isBlank()) "Config UUID is empty" else null
            com.skyvpn.app.domain.model.VPNProtocol.TROJAN ->
                if (password.isBlank()) "Config password is empty" else null
            com.skyvpn.app.domain.model.VPNProtocol.SHADOWSOCKS ->
                if (method.isBlank() || password.isBlank()) "Config Shadowsocks credentials are incomplete" else null
            com.skyvpn.app.domain.model.VPNProtocol.SOCKS,
            com.skyvpn.app.domain.model.VPNProtocol.HTTP -> null
            com.skyvpn.app.domain.model.VPNProtocol.SSH -> when {
                username.isBlank() -> "Config SSH username is empty"
                password.isBlank() -> "Config SSH password is empty"
                proxyHost.isNotBlank() && proxyEndpoint == null ->
                    "Config SSH proxy must be host:port"
                security == com.skyvpn.app.domain.model.SecurityType.REALITY ->
                    "Config SSH security must be NONE or TLS"
                transportType != com.skyvpn.app.domain.model.TransportType.TCP &&
                    transportType != com.skyvpn.app.domain.model.TransportType.WEBSOCKET ->
                    "Config SSH transport must be TCP or WebSocket"
                else -> null
            }
        }
    }

    private suspend fun autoConnectLastConfig() {
        startForeground(SkyVPNApp.VPN_NOTIFICATION_ID, createNotification("Preparing auto connect..."))
        val configId = settingsRepository.getLastUsedConfigId()
        if (configId > 0 && VpnService.prepare(this) == null) {
            connect(configId)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SkynetVPN:ConnectionWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Timber.w(e, "Failed to release wake lock")
        } finally {
            wakeLock = null
        }
    }

    private fun normalizedTrafficBytes(value: Long): Long =
        if (value == TrafficStats.UNSUPPORTED.toLong()) 0 else value

    private fun createNotification(content: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = Intent(this, SkyVPNService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this, 1, disconnectIntent, PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, SkyVPNApp.VPN_CHANNEL_ID)
            .setContentTitle("SkynetVPN")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .addAction(
                Notification.Action.Builder(
                    null, "Disconnect", disconnectPending
                ).build()
            )
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        private const val HEALTH_CHECK_INTERVAL_MS = 20_000L
        private const val HEALTH_PROBE_TIMEOUT_MS = 2_500
        private const val HEALTH_SLOW_LATENCY_MS = 3_000L
        private const val HEALTH_MAX_CONSECUTIVE_FAILURES = 2
        private const val HEALTH_WINDOW_SIZE = 5
        private const val HEALTH_MAX_FAILURES_IN_WINDOW = 3
        const val ACTION_CONNECT = "com.skyvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.skyvpn.app.DISCONNECT"
        const val ACTION_RECONNECT = "com.skyvpn.app.RECONNECT"
        const val ACTION_AUTO_CONNECT = "com.skyvpn.app.AUTO_CONNECT"
        const val EXTRA_CONFIG_ID = "extra_config_id"
    }
}
