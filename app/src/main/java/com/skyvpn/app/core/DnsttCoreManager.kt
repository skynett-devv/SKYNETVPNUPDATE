package com.skyvpn.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import kotlinx.coroutines.flow.MutableStateFlow
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the dnstt client used for SlowDNS configs.
 *
 * SlowDNS is NOT part of Xray core: the VMess/VLESS config only carries the
 * extra "slowdns"/"slowdnskey" fields, and this manager turns them into a
 * real DNS tunnel. dnstt-client exposes a single local TCP listener; every
 * connection to it is forwarded through DNS queries (via the configured
 * resolver, UDP/53) to the dnstt-server on the VPS. The caller points the
 * Xray outbound at [LOCAL_HOST]:[LOCAL_FORWARD_PORT] so the Xray stream
 * itself travels inside the DNS tunnel. The dnstt-server side must forward
 * to the server's Xray inbound for this to complete end to end.
 *
 * The binary is expected next to libxray.so as
 * jniLibs/<abi>/libdnstt-client.so (Android build of dnstt-client).
 * When it is missing, [hasBinary] is false and callers fall back to a
 * direct Xray connection.
 */
object DnsttCoreManager {

    const val LOCAL_HOST = "127.0.0.1"
    const val LOCAL_FORWARD_PORT = 17000

    private const val BinaryName = "libdnstt-client.so"

    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning

    private var coreProcess: Process? = null
    private var binaryFile: File? = null
    private var appContext: Context? = null
    private var lastError: String? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        binaryFile = findNativeExecutable(context, BinaryName)
        lastError = if (binaryFile == null) {
            "dnstt-client binary missing. Add jniLibs/<abi>/$BinaryName"
        } else {
            null
        }
        Timber.d("DnsttCoreManager initialized, binary=${binaryFile?.absolutePath}")
    }

    fun hasBinary(): Boolean = binaryFile?.exists() == true

    suspend fun start(nsDomain: String, pubKeyHex: String, dnsRemote: String): Boolean {
        return try {
            stop()
            val executable = binaryFile ?: run {
                lastError = "dnstt-client binary missing. Add jniLibs/<abi>/$BinaryName"
                Timber.e(lastError)
                _isRunning.value = false
                return false
            }
            val domain = nsDomain.trim()
            val pubkey = pubKeyHex.trim()
            if (domain.isBlank() || pubkey.isBlank()) {
                lastError = "SlowDNS domain/pubkey is empty"
                _isRunning.value = false
                return false
            }

            coreProcess = ProcessBuilder(
                executable.absolutePath,
                "-udp", normalizeResolver(dnsRemote),
                "-pubkey", pubkey,
                domain,
                "$LOCAL_HOST:$LOCAL_FORWARD_PORT"
            )
                .redirectErrorStream(true)
                .start()

            kotlinx.coroutines.delay(600)
            if (!isProcessAlive()) {
                val output = readProcessOutput(coreProcess)
                lastError = if (output.isNotBlank()) {
                    "dnstt-client exited: ${output.takeLast(240)}"
                } else {
                    "dnstt-client exited immediately for SlowDNS domain $domain"
                }
                Timber.e(lastError)
                _isRunning.value = false
                return false
            }

            lastError = null
            _isRunning.value = true
            Timber.i("dnstt-client started for $domain via ${normalizeResolver(dnsRemote)}")
            true
        } catch (e: Exception) {
            lastError = e.message ?: "Failed to start dnstt-client"
            Timber.e(e, "Failed to start dnstt-client")
            _isRunning.value = false
            false
        }
    }

    fun stop() {
        try {
            coreProcess?.let { process ->
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                }
            }
            coreProcess = null
            _isRunning.value = false
            Timber.i("dnstt-client stopped")
        } catch (e: Exception) {
            Timber.e(e, "Error stopping dnstt-client")
        }
    }

    fun isProcessAlive(): Boolean = coreProcess?.isAlive == true

    fun getLastError(): String? = lastError

    /**
     * DNS auto (default SlowDNS): pakai resolver bawaan operator dari sistem
     * Android, sama seperti HTTP Custom mode auto yang terbukti konek ke
     * server SlowDNS ePro. DNS manual 8.8.8.8/1.1.1.1 sering diblokir
     * operator sehingga query tunnel tidak pernah sampai server.
     * Nilai "auto", "auto://", atau kosong berarti auto. IP eksplisit
     * selain 8.8.8.8 tetap dihormati.
     */
    private fun normalizeResolver(dnsRemote: String): String {
        val raw = dnsRemote.trim().lowercase()
        val isAuto = raw.isBlank() || raw == "auto" || raw == "auto://" || raw == "8.8.8.8"
        val resolver = if (isAuto) systemDnsServer() ?: "8.8.8.8" else dnsRemote.trim()
        return if (resolver.contains(":")) resolver else "$resolver:53"
    }

    private fun systemDnsServer(): String? {
        val context = appContext ?: return null
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return null
            val props: LinkProperties = cm.getLinkProperties(network) ?: return null
            props.dnsServers.firstOrNull { it.hostAddress?.contains(":") == false }?.hostAddress
                ?: props.dnsServers.firstOrNull()?.hostAddress
        }.getOrNull()
    }

    private fun findNativeExecutable(context: Context, libraryName: String): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir ?: return null
        return File(nativeDir, libraryName).takeIf { it.exists() }
    }

    private fun readProcessOutput(process: Process?): String {
        if (process == null) return ""
        val output = runCatching {
            process.inputStream.bufferedReader().use { reader ->
                reader.readText()
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
            }
        }.getOrDefault("")
        return output
    }
}
