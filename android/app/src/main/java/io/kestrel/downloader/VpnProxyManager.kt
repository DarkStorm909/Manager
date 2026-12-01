package io.kestrel.downloader

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Kestrel VPN & Proxy Shield Controller.
 *
 * Provides:
 * 1. Real-time Android OS VPN detection (`NetworkCapabilities.TRANSPORT_VPN`) + interface inspection.
 * 2. Quick launch & status integration with installed Android VPN clients (WireGuard, ProtonVPN,
 *    Orbot/Tor, Cloudflare 1.1.1.1 WARP, Mullvad, OpenVPN, Windscribe, V2RayNG, SagerNet, etc.)
 *    plus Android System VPN Settings (`Settings.ACTION_VPN_SETTINGS`).
 * 3. Built-in Kestrel Browser & Download Engine Tunnel Router (`ProxyController` for live WebView
 *    tabs + automatic `proxy_url` sync for `yt-dlp` and `aria2c`), with presets for Orbot/Tor
 *    SOCKS5 (`127.0.0.1:9050`), V2Ray/Clash/SagerNet local SOCKS5 (`127.0.0.1:10808` / `7890`),
 *    and custom SOCKS5 / HTTP tunnels.
 * 4. Optional VPN Kill-Switch ("Require Active VPN / Tunnel before downloading").
 */
object VpnProxyManager {

    private const val PREFS = "kestrel_prefs"
    const val KEY_TUNNEL_ENABLED = "vpn_tunnel_enabled"
    const val KEY_TUNNEL_PRESET = "vpn_tunnel_preset"
    const val KEY_CUSTOM_PROXY_URL = "vpn_custom_proxy_url"
    const val KEY_REQUIRE_VPN = "vpn_require_active_guard"
    const val KEY_BYPASS_LAN = "vpn_bypass_lan"

    private val proxyExecutor = Executors.newSingleThreadExecutor()

    data class VpnClientApp(
        val name: String,
        val packageName: String,
        val subtitle: String,
        val installed: Boolean
    )

    data class TunnelPreset(
        val id: String,
        val label: String,
        val proxyUrl: String,
        val description: String
    )

    data class VpnStatusSnapshot(
        val systemVpnActive: Boolean,
        val tunnelProxyEnabled: Boolean,
        val activeProxyUrl: String,
        val requireVpnGuard: Boolean,
        val webViewProxySupported: Boolean,
        val statusSummary: String,
        val badgeLabel: String
    )

    val presets: List<TunnelPreset> = listOf(
        TunnelPreset(
            id = "system_vpn",
            label = "System VPN Only (Direct Interface)",
            proxyUrl = "",
            description = "Routes all Browser & Download traffic natively through Android's active VPN interface (WireGuard, ProtonVPN, WARP, etc.)."
        ),
        TunnelPreset(
            id = "orbot_tor",
            label = "Tor / Orbot SOCKS5 (127.0.0.1:9050)",
            proxyUrl = "socks5://127.0.0.1:9050",
            description = "Routes Kestrel Browser tabs and yt-dlp/aria2c downloads over local Orbot Tor SOCKS5 port 9050."
        ),
        TunnelPreset(
            id = "orbot_http",
            label = "Tor / Orbot HTTP Tunnel (127.0.0.1:8118)",
            proxyUrl = "http://127.0.0.1:8118",
            description = "Routes Kestrel Browser & Download Engine through Orbot HTTP tunnel on port 8118."
        ),
        TunnelPreset(
            id = "v2ray_socks",
            label = "V2Ray / Xray Local SOCKS5 (127.0.0.1:10808)",
            proxyUrl = "socks5://127.0.0.1:10808",
            description = "Connects to local V2RayNG / Xray core SOCKS5 inbound on 127.0.0.1:10808."
        ),
        TunnelPreset(
            id = "clash_mixed",
            label = "Clash / Sing-box Mixed Port (127.0.0.1:7890)",
            proxyUrl = "http://127.0.0.1:7890",
            description = "Connects to local Clash / Mihomo / Sing-box mixed proxy port 7890."
        ),
        TunnelPreset(
            id = "custom",
            label = "Custom SOCKS5 / HTTP Proxy Endpoint",
            proxyUrl = "",
            description = "Use your own socks5://host:port or http://user:pass@host:port endpoint for Browser & Downloads."
        )
    )

    private val knownVpnApps = listOf(
        Triple("WireGuard", "com.wireguard.android", "Fast modern kernel/userspace VPN"),
        Triple("Proton VPN", "ch.protonvpn.android", "Swiss no-logs VPN tunnel"),
        Triple("Orbot (Tor VPN)", "org.torproject.android", "Tor onion routing + SOCKS5 9050"),
        Triple("Cloudflare 1.1.1.1 WARP", "com.cloudflare.onedotonedotonedotone", "Encrypted WARP tunnel & DNS"),
        Triple("Mullvad VPN", "net.mullvad.mullvadvpn", "Privacy-focused WireGuard VPN"),
        Triple("OpenVPN Connect", "net.openvpn.openvpn", "Official OpenVPN profile client"),
        Triple("OpenVPN for Android", "de.blinkt.openvpn", "Open-source OpenVPN client"),
        Triple("Windscribe VPN", "com.windscribe.vpn", "VPN & firewall tunnel"),
        Triple("NordVPN", "com.nordvpn.android", "NordLynx / OpenVPN client"),
        Triple("Surfshark VPN", "com.surfshark.vpnclient.android", "WireGuard / IKEv2 VPN"),
        Triple("v2rayNG", "com.v2ray.ang", "VLESS / VMess / Trojan / Shadowsocks"),
        Triple("SagerNet / NekoBox", "io.nekohasekai.sagernet", "Universal proxy/VPN toolchain")
    )

    fun isSystemVpnActive(context: Context): Boolean {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNet = cm.activeNetwork
            if (activeNet != null) {
                val caps = cm.getNetworkCapabilities(activeNet)
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return true
                }
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    fun isWebViewProxySupported(): Boolean {
        return runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        }.getOrDefault(false)
    }

    fun getSelectedPresetId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_TUNNEL_PRESET, "system_vpn") ?: "system_vpn"
    }

    fun isTunnelEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_TUNNEL_ENABLED, false)
    }

    fun isRequireVpnEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_REQUIRE_VPN, false)
    }

    fun isBypassLanEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_BYPASS_LAN, true)
    }

    fun getCustomProxyUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val custom = prefs.getString(KEY_CUSTOM_PROXY_URL, "")?.trim().orEmpty()
        if (custom.isNotEmpty()) return custom
        return prefs.getString("proxy_url", "")?.trim().orEmpty()
    }

    fun resolveEffectiveProxyUrl(context: Context): String {
        if (!isTunnelEnabled(context)) {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("proxy_url", "")?.trim().orEmpty()
        }
        val presetId = getSelectedPresetId(context)
        return when (presetId) {
            "system_vpn" -> ""
            "custom" -> getCustomProxyUrl(context)
            else -> presets.firstOrNull { it.id == presetId }?.proxyUrl.orEmpty()
        }
    }

    fun isProtectedNow(context: Context): Boolean {
        return isSystemVpnActive(context) || (isTunnelEnabled(context) && resolveEffectiveProxyUrl(context).isNotBlank())
    }

    fun snapshot(context: Context): VpnStatusSnapshot {
        val sysVpn = isSystemVpnActive(context)
        val tunnelOn = isTunnelEnabled(context)
        val proxyUrl = resolveEffectiveProxyUrl(context)
        val guard = isRequireVpnEnabled(context)
        val wvSupported = isWebViewProxySupported()

        val badge = when {
            sysVpn && proxyUrl.isNotBlank() -> "VPN+PRX"
            sysVpn -> "VPN ON"
            tunnelOn && proxyUrl.isNotBlank() -> "TUNNEL"
            guard -> "GUARD"
            else -> "VPN"
        }

        val summary = when {
            sysVpn && proxyUrl.isNotBlank() ->
                "Android System VPN Active + Kestrel Tunnel ($proxyUrl)"
            sysVpn ->
                "Protected: Android System VPN Tunnel Active (TRANSPORT_VPN)"
            tunnelOn && proxyUrl.isNotBlank() ->
                "Protected: Kestrel Browser & Engine Tunnel Active ($proxyUrl)"
            guard ->
                "VPN Guard Armed — Downloads blocked until VPN or Tunnel connects"
            else ->
                "Direct Connection (No active VPN or proxy tunnel)"
        }

        return VpnStatusSnapshot(
            systemVpnActive = sysVpn,
            tunnelProxyEnabled = tunnelOn && proxyUrl.isNotBlank(),
            activeProxyUrl = proxyUrl,
            requireVpnGuard = guard,
            webViewProxySupported = wvSupported,
            statusSummary = summary,
            badgeLabel = badge
        )
    }

    /**
     * Applies or clears the live `androidx.webkit.ProxyController` override for all WebViews in
     * Kestrel and synchronizes `proxy_url` in SharedPreferences for `yt-dlp` and `aria2c`.
     */
    fun syncRuntimeProxy(context: Context, onComplete: ((Boolean, String) -> Unit)? = null) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tunnelOn = isTunnelEnabled(appCtx)
        val effectiveProxy = resolveEffectiveProxyUrl(appCtx)

        // Keep Download Engine `proxy_url` synced when Kestrel Tunnel mode manages it
        if (tunnelOn) {
            prefs.edit().putString("proxy_url", effectiveProxy).apply()
        } else if (getSelectedPresetId(appCtx) != "custom") {
            prefs.edit().putString("proxy_url", "").apply()
        }

        if (!isWebViewProxySupported()) {
            onComplete?.invoke(false, "Engine proxy synced; WebView ProxyController unsupported on this OS WebView")
            return
        }

        runCatching {
            val controller = ProxyController.getInstance()
            if (effectiveProxy.isBlank()) {
                controller.clearProxyOverride(proxyExecutor) {
                    onComplete?.invoke(true, "Direct connection restored")
                }
            } else {
                val normalizedRule = normalizeForWebViewProxyRule(effectiveProxy)
                val builder = ProxyConfig.Builder().addProxyRule(normalizedRule)
                if (isBypassLanEnabled(appCtx)) {
                    builder.addBypassRule("<local>")
                    builder.addBypassRule("127.0.0.1")
                    builder.addBypassRule("localhost")
                    builder.addBypassRule("10.*")
                    builder.addBypassRule("192.168.*")
                }
                controller.setProxyOverride(builder.build(), proxyExecutor) {
                    onComplete?.invoke(true, "Browser & Download tunnel active: $normalizedRule")
                }
            }
        }.onFailure { err ->
            onComplete?.invoke(false, err.message ?: "Proxy override error")
        }
    }

    private fun normalizeForWebViewProxyRule(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("socks5h://", ignoreCase = true) ->
                "socks5://" + trimmed.substringAfter("://")
            trimmed.startsWith("socks://", ignoreCase = true) ->
                "socks5://" + trimmed.substringAfter("://")
            trimmed.contains("://") -> trimmed
            else -> "http://$trimmed"
        }
    }

    fun updateConfiguration(
        context: Context,
        enabled: Boolean,
        presetId: String,
        customProxyUrl: String,
        requireVpnGuard: Boolean,
        bypassLan: Boolean,
        onApplied: ((Boolean, String) -> Unit)? = null
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_TUNNEL_ENABLED, enabled)
            .putString(KEY_TUNNEL_PRESET, presetId)
            .putString(KEY_CUSTOM_PROXY_URL, customProxyUrl.trim())
            .putBoolean(KEY_REQUIRE_VPN, requireVpnGuard)
            .putBoolean(KEY_BYPASS_LAN, bypassLan)
            .apply()
        syncRuntimeProxy(context, onApplied)
    }

    fun detectVpnApps(context: Context): List<VpnClientApp> {
        val pm = context.packageManager
        return knownVpnApps.map { (name, pkg, sub) ->
            val installed = runCatching {
                pm.getLaunchIntentForPackage(pkg) != null ||
                    pm.getPackageInfo(pkg, 0) != null
            }.getOrDefault(false)
            VpnClientApp(name = name, packageName = pkg, subtitle = sub, installed = installed)
        }.sortedByDescending { it.installed }
    }

    fun launchVpnApp(context: Context, packageName: String): Boolean {
        return runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openSystemVpnSettings(context: Context): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.recoverCatching {
            val fallback = Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
    }

    /**
     * Quick TCP reachability probe for a configured local/remote proxy host:port.
     */
    fun probeProxyEndpoint(proxyUrl: String, timeoutMs: Int = 1800): Pair<Boolean, String> {
        val clean = proxyUrl.trim()
        if (clean.isBlank()) return false to "No proxy endpoint configured"
        return runCatching {
            val withoutScheme = clean.substringAfter("://", clean).substringAfterLast("@")
            val host = withoutScheme.substringBefore(":").trim()
            val port = withoutScheme.substringAfter(":", "8080").substringBefore("/").toIntOrNull() ?: 8080
            val start = System.currentTimeMillis()
            Socket(Proxy.NO_PROXY).use { sock ->
                sock.connect(InetSocketAddress(host, port), timeoutMs)
            }
            val rtt = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            true to "Reachable ($host:$port responded in ${rtt} ms)"
        }.getOrElse { e ->
            false to "Unreachable (${e.javaClass.simpleName}: ${e.message ?: "connection refused"})"
        }
    }
}
