package com.skyvpn.app.domain.model

data class AppSettings(
    val autoConnect: Boolean = false,
    val autoReconnect: Boolean = true,
    val retryDelay: Long = 1000,
    val maxRetryCount: Int = 10,
    val dnsMode: String = "remote",
    val customDnsEnabled: Boolean = false,
    val customDnsPreset: String = "google",
    val customDns1: String = "8.8.8.8",
    val customDns2: String = "8.8.4.4",
    val enableIPv4: Boolean = true,
    val enableIPv6: Boolean = false,
    val mtu: Int = 1500,
    val enableUDP: Boolean = true,
    val enableTCP: Boolean = true,
    val enableFakeDNS: Boolean = false,
    val bypassLAN: Boolean = true,
    val perAppVPN: Boolean = false,
    val selectedApps: List<String> = emptyList(),
    val killSwitch: Boolean = false,
    val autoPingLog: Boolean = false,
    val showSshBanner: Boolean = true,
    val isDarkTheme: Boolean? = null,
    val lastUsedConfigId: Long = -1
)
