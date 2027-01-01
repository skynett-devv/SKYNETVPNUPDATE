package com.skyvpn.app.presentation.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onNavigateBack: () -> Unit
) {
    val settings by viewModel.settings.collectAsState()
    var showDnsDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SettingsSection("Connection") {
                SettingsSwitch(
                    title = "Auto Connect",
                    subtitle = "Connect automatically when app opens",
                    checked = settings.autoConnect,
                    onCheckedChange = { viewModel.updateAutoConnect(it) }
                )
                SettingsSwitch(
                    title = "Auto Reconnect",
                    subtitle = "Automatically reconnect when connection is lost",
                    checked = settings.autoReconnect,
                    onCheckedChange = { viewModel.updateAutoReconnect(it) }
                )
                SettingsSwitch(
                    title = "Auto Ping di Log",
                    subtitle = "Tulis hasil ping tiap 10 detik ke log saat terhubung",
                    checked = settings.autoPingLog,
                    onCheckedChange = { viewModel.updateAutoPingLog(it) }
                )
                SettingsSwitch(
                    title = "Banner SSH di Log",
                    subtitle = "Tampilkan banner server SSH di log seperti HTTP Custom",
                    checked = settings.showSshBanner,
                    onCheckedChange = { viewModel.updateShowSshBanner(it) }
                )
                SettingsSwitch(
                    title = "Kill Switch",
                    subtitle = "Block all traffic when VPN disconnects",
                    checked = settings.killSwitch,
                    onCheckedChange = { viewModel.updateKillSwitch(it) }
                )
            }

            SettingsSection("Reconnect") {
                SettingsSlider(
                    title = "Retry Delay",
                    value = settings.retryDelay.toFloat(),
                    onValueChange = { viewModel.updateRetryDelay(it.toLong()) },
                    valueRange = 500f..10000f,
                    steps = 18,
                    valueLabel = "${settings.retryDelay}ms"
                )
                SettingsSlider(
                    title = "Max Retry Count",
                    value = settings.maxRetryCount.toFloat(),
                    onValueChange = { viewModel.updateMaxRetryCount(it.toInt()) },
                    valueRange = 1f..50f,
                    steps = 48,
                    valueLabel = "${settings.maxRetryCount}"
                )
            }

            SettingsSection("Network") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showDnsDialog = true }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "DNS Kustom", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = if (settings.customDnsEnabled)
                                "Aktif: ${settings.customDns1}" +
                                    if (settings.customDns2.isNotBlank()) ", ${settings.customDns2}" else ""
                            else "Mati, pakai DNS bawaan config",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                    Text(text = "›", style = MaterialTheme.typography.titleLarge)
                }
                SettingsSwitch(
                    title = "IPv4",
                    subtitle = "Enable IPv4 tunnel address and routes",
                    checked = settings.enableIPv4,
                    onCheckedChange = { viewModel.updateEnableIPv4(it) }
                )
                SettingsSwitch(
                    title = "IPv6",
                    subtitle = "Enable IPv6 tunnel address and routes",
                    checked = settings.enableIPv6,
                    onCheckedChange = { viewModel.updateEnableIPv6(it) }
                )
                SettingsSwitch(
                    title = "UDP",
                    subtitle = "Allow UDP forwarding through the tunnel",
                    checked = settings.enableUDP,
                    onCheckedChange = { viewModel.updateEnableUDP(it) }
                )
                SettingsSwitch(
                    title = "TCP",
                    subtitle = "Allow TCP forwarding through the tunnel",
                    checked = settings.enableTCP,
                    onCheckedChange = { viewModel.updateEnableTCP(it) }
                )
                SettingsSwitch(
                    title = "FakeDNS",
                    subtitle = "Use FakeDNS mode when supported by the core",
                    checked = settings.enableFakeDNS,
                    onCheckedChange = { viewModel.updateEnableFakeDNS(it) }
                )
                SettingsSwitch(
                    title = "Bypass LAN",
                    subtitle = "Exclude local network traffic from VPN",
                    checked = settings.bypassLAN,
                    onCheckedChange = { viewModel.updateBypassLAN(it) }
                )
                SettingsSwitch(
                    title = "Per-App VPN",
                    subtitle = "Route only selected apps through VPN",
                    checked = settings.perAppVPN,
                    onCheckedChange = { viewModel.updatePerAppVPN(it) }
                )
            }

            SettingsSection("Advanced") {
                SettingsSlider(
                    title = "MTU",
                    value = settings.mtu.toFloat(),
                    onValueChange = { viewModel.updateMTU(it.toInt()) },
                    valueRange = 1200f..1500f,
                    steps = 5,
                    valueLabel = "${settings.mtu}"
                )
            }

            SettingsSection("Appearance") {
                SettingsSwitch(
                    title = "Dark Theme",
                    subtitle = when (settings.isDarkTheme) {
                        true -> "Dark mode enabled"
                        false -> "Light mode enabled"
                        null -> "Follow system"
                    },
                    checked = settings.isDarkTheme == true,
                    onCheckedChange = { viewModel.updateDarkTheme(it) }
                )
            }
        }
    }
    if (showDnsDialog) {
        CustomDnsDialog(
            initialEnabled = settings.customDnsEnabled,
            initialPreset = settings.customDnsPreset,
            initialDns1 = settings.customDns1,
            initialDns2 = settings.customDns2,
            onDismiss = { showDnsDialog = false },
            onSave = { enabled, preset, dns1, dns2 ->
                viewModel.updateCustomDns(enabled, preset, dns1, dns2)
                showDnsDialog = false
            }
        )
    }
}


@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(horizontal = 4.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun SettingsSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SettingsSlider(
    title: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    valueLabel: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth()
        )
    }
}


@Composable
private fun CustomDnsDialog(
    initialEnabled: Boolean,
    initialPreset: String,
    initialDns1: String,
    initialDns2: String,
    onDismiss: () -> Unit,
    onSave: (Boolean, String, String, String) -> Unit
) {
    var enabled by remember { mutableStateOf(initialEnabled) }
    var preset by remember { mutableStateOf(initialPreset) }
    var dns1 by remember { mutableStateOf(initialDns1) }
    var dns2 by remember { mutableStateOf(initialDns2) }
    var menuOpen by remember { mutableStateOf(false) }
    fun validIp(v: String): Boolean {
        val parts = v.trim().split(".")
        return parts.size == 4 && parts.all { it.isNotEmpty() && it.toIntOrNull() in 0..255 }
    }
    val dns1Ok = validIp(dns1)
    val dns2Ok = dns2.isBlank() || validIp(dns2)
    val presetLabel = when (preset) {
        "cloudflare" -> "Cloudflare DNS"
        "custom" -> "Kustom"
        else -> "Google Public DNS"
    }
    val presetDesc = when (preset) {
        "cloudflare" -> "DNS cepat dan privat dari Cloudflare"
        "custom" -> "Isi alamat DNS sendiri"
        else -> "DNS publik global yang andal"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tetapkan DNS", maxLines = 1) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Aktifkan DNS Kustom", style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                        enabled = false; preset = "google"; dns1 = "8.8.8.8"; dns2 = "8.8.4.4"
                    }) { Text("Atur Ulang", maxLines = 1, softWrap = false) }
                }
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) { menuOpen = true }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(presetLabel, style = MaterialTheme.typography.bodyLarge)
                        Text("▾", style = MaterialTheme.typography.titleLarge)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Google Public DNS") },
                            onClick = { preset = "google"; dns1 = "8.8.8.8"; dns2 = "8.8.4.4"; menuOpen = false }
                        )
                        DropdownMenuItem(
                            text = { Text("Cloudflare DNS") },
                            onClick = { preset = "cloudflare"; dns1 = "1.1.1.1"; dns2 = "1.0.0.1"; menuOpen = false }
                        )
                        DropdownMenuItem(
                            text = { Text("Kustom") },
                            onClick = { preset = "custom"; menuOpen = false }
                        )
                    }
                }
                Text(
                    presetDesc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
                OutlinedTextField(
                    value = dns1,
                    onValueChange = { dns1 = it; preset = "custom" },
                    label = { Text("DNS 1") },
                    singleLine = true,
                    enabled = enabled,
                    isError = enabled && !dns1Ok,
                    supportingText = if (enabled && !dns1Ok) ({ Text("Alamat IP tidak valid") }) else null,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = dns2,
                    onValueChange = { dns2 = it; preset = "custom" },
                    label = { Text("DNS 2 (opsional)") },
                    singleLine = true,
                    enabled = enabled,
                    isError = enabled && !dns2Ok,
                    supportingText = if (enabled && !dns2Ok) ({ Text("Alamat IP tidak valid") }) else null,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = !enabled || (dns1Ok && dns2Ok),
                onClick = { onSave(enabled, preset, dns1.trim(), dns2.trim()) }
            ) { Text("Simpan", maxLines = 1, softWrap = false) }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("Batal", maxLines = 1, softWrap = false)
            }
        }
    )
}
