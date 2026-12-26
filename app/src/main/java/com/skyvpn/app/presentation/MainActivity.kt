package com.skyvpn.app.presentation

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.skyvpn.app.presentation.about.AboutScreen
import com.skyvpn.app.presentation.config.ConfigListScreen
import com.skyvpn.app.presentation.config.ConfigListViewModel
import com.skyvpn.app.presentation.home.HomeScreen
import com.skyvpn.app.presentation.home.HomeViewModel
import com.skyvpn.app.presentation.log.LogScreen
import com.skyvpn.app.presentation.log.LogViewModel
import com.skyvpn.app.presentation.settings.SettingsScreen
import com.skyvpn.app.presentation.settings.SettingsViewModel
import com.skyvpn.app.presentation.splash.SplashScreen
import com.skyvpn.app.presentation.stats.StatsScreen
import com.skyvpn.app.presentation.stats.StatsViewModel
import com.skyvpn.app.presentation.theme.SkyVPNTheme
import com.skyvpn.app.service.SkyVPNService
import com.skyvpn.app.util.AppUpdateChecker
import com.skyvpn.app.util.AppUpdateInfo
import com.skyvpn.app.domain.usecase.ImportConfigUseCase
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var importConfigUseCase: ImportConfigUseCase

    private var pendingConnectConfigId: Long? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            pendingConnectConfigId?.let { connectVPN(it) }
        }
        pendingConnectConfigId = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleImportIntent(intent)
        if (!com.skyvpn.app.util.BatteryOptimizationHelper.isIgnoring(this)) {
            runCatching { startActivity(com.skyvpn.app.util.BatteryOptimizationHelper.requestIntent(this)) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            SkyVPNTheme {
                val context = this@MainActivity
                var availableUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
                var isUpdateDialogDismissed by remember { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    availableUpdate = AppUpdateChecker.checkForUpdate(context)
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val navController = rememberNavController()

                    NavHost(
                        navController = navController,
                        startDestination = "splash"
                    ) {
                        composable("splash") {
                            SplashScreen(
                                onNavigateHome = {
                                    navController.navigate("home") {
                                        popUpTo("splash") { inclusive = true }
                                    }
                                }
                            )
                        }
                        composable("home") {
                            val viewModel: HomeViewModel = hiltViewModel()
                            val configs by viewModel.configs.collectAsState()
                            val lastUsedConfigId by viewModel.lastUsedConfigId.collectAsState()
                            HomeScreen(
                                connectionState = viewModel.connectionState.collectAsState().value,
                                configs = configs,
                                lastUsedConfigId = lastUsedConfigId,
                                onConnect = { configId -> handleConnect(configId) },
                                onDisconnect = { handleDisconnect() },
                                onNavigateConfigs = { navController.navigate("configs") },
                                onNavigateSettings = { navController.navigate("settings") },
                                onNavigateLogs = { navController.navigate("logs") },
                                onNavigateStats = { navController.navigate("stats") },
                                onNavigateAbout = { navController.navigate("about") }
                            )
                        }
                        composable("configs") {
                            val viewModel: ConfigListViewModel = hiltViewModel()
                            ConfigListScreen(
                                viewModel = viewModel,
                                onNavigateBack = { navController.popBackStack() }
                            )
                        }
                        composable("settings") {
                            val viewModel: SettingsViewModel = hiltViewModel()
                            SettingsScreen(
                                viewModel = viewModel,
                                onNavigateBack = { navController.popBackStack() }
                            )
                        }
                        composable("logs") {
                            val viewModel: LogViewModel = hiltViewModel()
                            LogScreen(
                                viewModel = viewModel,
                                onNavigateBack = { navController.popBackStack() }
                            )
                        }
                        composable("stats") {
                            val viewModel: StatsViewModel = hiltViewModel()
                            StatsScreen(
                                viewModel = viewModel,
                                onNavigateBack = { navController.popBackStack() }
                            )
                        }
                        composable("about") {
                            AboutScreen(
                                onNavigateBack = { navController.popBackStack() }
                            )
                        }
                    }
                }

                availableUpdate?.let { updateInfo ->
                    if (!isUpdateDialogDismissed) {
                        AlertDialog(
                            onDismissRequest = { isUpdateDialogDismissed = true },
                            title = { Text("Update tersedia") },
                            text = {
                                Text(
                                    "${updateInfo.message}\n\n" +
                                        "Versi terbaru: ${updateInfo.versionName}\n\n" +
                                        "Download lalu pasang menimpa aplikasi lama. Config dan setting tetap."
                                )
                            },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        isUpdateDialogDismissed = true
                                        val opened = AppUpdateChecker.openDownload(
                                            context,
                                            updateInfo.apkUrl
                                        )
                                        if (!opened) {
                                            Toast.makeText(
                                                context,
                                                "Tidak dapat membuka link update",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                ) {
                                    Text("Update")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { isUpdateDialogDismissed = true }) {
                                    Text("Nanti")
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleImportIntent(intent)
    }

    /** Deep-link skynetvpn://import?config=... dan buka file config .json/.txt */
    private fun handleImportIntent(intent: Intent?) {
        val data = intent?.data ?: return
        lifecycleScope.launch {
            val raw = when {
                data.scheme == "skynetvpn" || data.scheme == "1ftunnel" ->
                    data.getQueryParameter("config") ?: data.getQueryParameter("url") ?: ""
                else -> runCatching {
                    contentResolver.openInputStream(data)?.bufferedReader()?.readText() ?: ""
                }.getOrDefault("")
            }
            if (raw.isBlank()) return@launch
            val result = importConfigUseCase.importMultiple(raw)
            val msg = result.fold(
                onSuccess = { if (it > 0) "Berhasil import $it config" else "Config tidak dikenali" },
                onFailure = { "Gagal import config: ${it.message}" }
            )
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun handleConnect(configId: Long) {
        val prepareIntent = android.net.VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingConnectConfigId = configId
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            connectVPN(configId)
        }
    }

    private fun connectVPN(configId: Long = -1) {
        val intent = Intent(this, SkyVPNService::class.java).apply {
            action = SkyVPNService.ACTION_CONNECT
            putExtra(SkyVPNService.EXTRA_CONFIG_ID, configId)
        }
        startVpnServiceSafely(intent, foreground = true)
    }

    private fun handleDisconnect() {
        val intent = Intent(this, SkyVPNService::class.java).apply {
            action = SkyVPNService.ACTION_DISCONNECT
        }
        startVpnServiceSafely(intent, foreground = false)
    }

    private fun startVpnServiceSafely(intent: Intent, foreground: Boolean) {
        runCatching {
            if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        }.onFailure {
            android.util.Log.e("SkynetVPN/MainActivity", "Failed to start VPN service", it)
        }
    }
}
