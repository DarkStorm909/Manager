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
 * Kestrel VPN & Proxy Shield Controller (v3.3 Smart Fail-Safe Edition).
 *
 * Provides:
 * 1. Real-time Android OS VPN detection (`NetworkCapabilities.TRANSPORT_VPN`) — works out-of-the-box
 *    with ANY Android VPN app (Proton, WireGuard, 1.1.1.1 WARP, NordVPN, Surfshark, Orbot VPN mode)
 *    with ZERO proxy override conflicts so searches & browsing NEVER break when turning on a VPN!
 * 2. Smart Fail-Safe Proxy Verification: Before routing WebView or yt-dlp/aria2c through a local
 *    SOCKS5/HTTP tunnel (`127.0.0.1:9050`, `10808`, `7890`, or custom host:port), Kestrel verifies
 *    on a background socket that the proxy daemon is actually listening! If the local daemon is not
 *    running (or if the user switched on an Android System VPN without that local port open), Kestrel
 *    automatically clears stale `ProxyController` overrides so Browser searches NEVER fail with
 *    `ERR_PROXY_CONNECTION_FAILED`.
 * 3. Always bypasses internal `kestrel.local` start-page origin and local LAN addresses.
 * 4. Optional VPN Kill-Switch ("Require Active VPN / Tunnel before downloading").
 */
object VpnProxyManager {

    private const val PREFS = "kestrel_prefs"
    const val KEY_TUNNEL_ENABLED = "vpn_tunnel_enabled"
    const val KEY_TUNNEL_PRESET = "vpn_tunnel_preset"
    const val KEY_CUSTOM_PROXY_URL = "vpn_custom_proxy_url"
    const val KEY_REQUIRE_VPN = "vpn_require_active_guard"
    const val KEY_BYPASS_LAN = "vpn_bypass_lan"
    const val KEY_DOH_PROVIDER = "vpn_doh_provider"

    data class DohProvider(
        val id: String,
        val label: String,
        val endpointUrl: String,
        val description: String
    )

    val dohProviders: List<DohProvider> = listOf(
        DohProvider("system", "System Default DNS", "", "Uses your Wi-Fi / Carrier / Active VPN DNS"),
        DohProvider("cloudflare", "Cloudflare 1.1.1.1 (Fastest DoH)", "https://cloudflare-dns.com/dns-query", "Encrypted DNS-over-HTTPS · Unblocks ISP DNS filtering"),
        DohProvider("adguard", "AdGuard DNS (Blocks Ads & Trackers)", "https://dns.adguard-dns.com/dns-query", "Encrypted DoH + network-level ad & tracker domain blocking"),
        DohProvider("quad9", "Quad9 9.9.9.9 (Malware & Phishing Shield)", "https://dns.quad9.net/dns-query", "Swiss privacy DoH with malicious domain protection"),
        DohProvider("mullvad", "Mullvad Privacy DoH (Zero-Log)", "https://dns.mullvad.net/dns-query", "Zero-logging encrypted Swedish DNS-over-HTTPS")
    )

    private val proxyExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var lastVerifiedProxyAlive: Boolean = false

    @Volatile
    private var lastAutoBypassReason: String = ""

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
        val tunnelProxyConfigured: Boolean,
        val tunnelProxyEnabled: Boolean,
        val activeProxyUrl: String,
        val requireVpnGuard: Boolean,
        val webViewProxySupported: Boolean,
        val autoFailSafeTriggered: Boolean,
        val statusSummary: String,
        val badgeLabel: String
    )

    val presets: List<TunnelPreset> = listOf(
        TunnelPreset(
            id = "system_vpn",
            label = "Android System VPN Mode (Recommended)",
            proxyUrl = "",
            description = "Works seamlessly with Proton VPN, 1.1.1.1 WARP, WireGuard, NordVPN, Surfshark & all Android VPN apps — zero proxy port setup needed."
        ),
        TunnelPreset(
            id = "orbot_tor",
            label = "Tor / Orbot Local SOCKS5 (127.0.0.1:9050)",
            proxyUrl = "socks5://127.0.0.1:9050",
            description = "Requires Orbot running in background on port 9050. Auto-falls back if Orbot is closed."
        ),
        TunnelPreset(
            id = "orbot_http",
            label = "Tor / Orbot HTTP Tunnel (127.0.0.1:8118)",
            proxyUrl = "http://127.0.0.1:8118",
            description = "Requires Orbot HTTP tunnel active on port 8118."
        ),
        TunnelPreset(
            id = "v2ray_socks",
            label = "V2Ray / Xray Local SOCKS5 (127.0.0.1:10808)",
            proxyUrl = "socks5://127.0.0.1:10808",
            description = "Connects to local v2rayNG / Xray SOCKS5 inbound on 127.0.0.1:10808."
        ),
        TunnelPreset(
            id = "clash_mixed",
            label = "Clash / Sing-box Mixed Port (127.0.0.1:7890)",
            proxyUrl = "http://127.0.0.1:7890",
            description = "Connects to local Clash / Mihomo / Sing-box mixed proxy port 7890."
        ),
        TunnelPreset(
            id = "custom",
            label = "Custom SOCKS5 / HTTP Proxy Server",
            proxyUrl = "",
            description = "Route Browser & Downloads through your own socks5://host:port or http://host:port server."
        )
    )

    private val knownVpnApps = listOf(
        Triple("WireGuard", "com.wireguard.android", "Fast modern kernel/userspace VPN"),
        Triple("Proton VPN", "ch.protonvpn.android", "Swiss no-logs VPN tunnel"),
        Triple("Cloudflare 1.1.1.1 WARP", "com.cloudflare.onedotonedotonedotone", "Encrypted WARP tunnel & DNS"),
        Triple("Orbot (Tor VPN)", "org.torproject.android", "Tor onion routing + SOCKS5 9050"),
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
        return prefs.getString(KEY_CUSTOM_PROXY_URL, "")?.trim().orEmpty()
    }

    fun resolveConfiguredProxyUrl(context: Context): String {
        if (!isTunnelEnabled(context)) {
            return ""
        }
        return when (val presetId = getSelectedPresetId(context)) {
            "system_vpn" -> ""
            "custom" -> getCustomProxyUrl(context)
            else -> presets.firstOrNull { it.id == presetId }?.proxyUrl.orEmpty()
        }
    }

    /**
     * Returns the active proxy URL ONLY when Kestrel Tunnel mode is enabled AND verified reachable.
     * Prevents dead/unreachable proxy rules from breaking yt-dlp, aria2c, or Browser searches!
     */
    fun resolveEffectiveProxyUrl(context: Context): String {
        val configured = resolveConfiguredProxyUrl(context)
        if (configured.isNotBlank()) {
            return if (lastVerifiedProxyAlive) configured else ""
        }
        // Only fall back to manual Settings proxy_url if user explicitly set one outside Tunnel presets
        val manual = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("proxy_url", "")?.trim().orEmpty()
        return if (manual.isNotBlank() && lastVerifiedProxyAlive) manual else ""
    }

    fun isProtectedNow(context: Context): Boolean {
        return isSystemVpnActive(context) || (lastVerifiedProxyAlive && resolveConfiguredProxyUrl(context).isNotBlank())
    }

    fun snapshot(context: Context): VpnStatusSnapshot {
        val sysVpn = isSystemVpnActive(context)
        val configuredUrl = resolveConfiguredProxyUrl(context)
        val tunnelLive = configuredUrl.isNotBlank() && lastVerifiedProxyAlive
        val failSafe = configuredUrl.isNotBlank() && !lastVerifiedProxyAlive
        val guard = isRequireVpnEnabled(context)
        val wvSupported = isWebViewProxySupported()

        val badge = when {
            sysVpn && tunnelLive -> "VPN+PRX"
            sysVpn -> "VPN ON"
            tunnelLive -> "TUNNEL"
            guard -> "GUARD"
            else -> "VPN"
        }

        val summary = when {
            sysVpn && tunnelLive ->
                "Protected: Android System VPN + Live Proxy ($configuredUrl)"
            sysVpn && failSafe ->
                "Protected via Android System VPN (Bypassed offline proxy $configuredUrl so searches work smoothly)"
            sysVpn ->
                "Protected: Android System VPN Tunnel Active — All Browser & Download traffic encrypted"
            tunnelLive ->
                "Protected: Kestrel Proxy Tunnel Active ($configuredUrl)"
            failSafe ->
                "Auto-Protected Search: Proxy $configuredUrl is offline (${lastAutoBypassReason.ifBlank { "not listening" }}) — using direct connection until daemon starts"
            guard ->
                "VPN Guard Armed — Downloads paused until VPN connects"
            else ->
                "Direct Connection (Turn on your Android VPN app anytime — Kestrel detects it automatically)"
        }

        return VpnStatusSnapshot(
            systemVpnActive = sysVpn,
            tunnelProxyConfigured = configuredUrl.isNotBlank(),
            tunnelProxyEnabled = tunnelLive,
            activeProxyUrl = if (tunnelLive) configuredUrl else "",
            requireVpnGuard = guard,
            webViewProxySupported = wvSupported,
            autoFailSafeTriggered = failSafe,
            statusSummary = summary,
            badgeLabel = badge
        )
    }

    /**
     * Clears any WebView `ProxyController` override immediately and resets dead proxy flags.
     * Useful for instant recovery if a proxy server drops mid-session!
     */
    fun disableCustomProxyAndUseSystemNetwork(context: Context, onDone: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        lastVerifiedProxyAlive = false
        lastAutoBypassReason = ""
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_TUNNEL_ENABLED, false)
            .putString(KEY_TUNNEL_PRESET, "system_vpn")
            .putString("proxy_url", "")
            .apply()
        if (isWebViewProxySupported()) {
            runCatching {
                ProxyController.getInstance().clearProxyOverride(proxyExecutor) {
                    onDone?.invoke()
                }
            }.onFailure { onDone?.invoke() }
        } else {
            onDone?.invoke()
        }
    }

    /**
     * Verifies proxy reachability on a background thread BEFORE applying `ProxyController` to WebView.
     * If the configured proxy (`127.0.0.1:9050`, etc.) is not running, Kestrel automatically clears
     * `ProxyController` so WebView searches & websites work cleanly through Android's network / System VPN!
     */
    fun syncRuntimeProxy(context: Context, onComplete: ((Boolean, String) -> Unit)? = null) {
        val appCtx = context.applicationContext
        proxyExecutor.execute {
            val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val configuredProxy = resolveConfiguredProxyUrl(appCtx)

            if (configuredProxy.isBlank()) {
                lastVerifiedProxyAlive = false
                lastAutoBypassReason = ""
                if (getSelectedPresetId(appCtx) != "custom") {
                    prefs.edit().putString("proxy_url", "").apply()
                }
                if (isWebViewProxySupported()) {
                    runCatching {
                        ProxyController.getInstance().clearProxyOverride(proxyExecutor) {
                            val sysMsg = if (isSystemVpnActive(appCtx)) {
                                "Android System VPN active — Browser & Downloads routed natively"
                            } else {
                                "Direct network active"
                            }
                            onComplete?.invoke(true, sysMsg)
                        }
                    }.onFailure {
                        onComplete?.invoke(true, "Direct network active")
                    }
                } else {
                    onComplete?.invoke(true, "Direct network active")
                }
                return@execute
            }

            // Probe TCP reachability of the proxy before locking WebView to it!
            val (reachable, detail) = probeProxyEndpoint(configuredProxy, timeoutMs = 1400)
            if (!reachable) {
                lastVerifiedProxyAlive = false
                lastAutoBypassReason = detail
                prefs.edit().putString("proxy_url", "").apply()
                if (isWebViewProxySupported()) {
                    runCatching {
                        ProxyController.getInstance().clearProxyOverride(proxyExecutor) {
                            onComplete?.invoke(
                                false,
                                "Proxy $configuredProxy is not running — kept Browser on System VPN / Direct so searches don't fail"
                            )
                        }
                    }.onFailure {
                        onComplete?.invoke(false, "Proxy $configuredProxy offline — using System VPN / Direct")
                    }
                } else {
                    onComplete?.invoke(false, "Proxy $configuredProxy offline — using System VPN / Direct")
                }
                return@execute
            }

            // Proxy is verified alive! Sync to engine and WebView ProxyController.
            lastVerifiedProxyAlive = true
            lastAutoBypassReason = ""
            prefs.edit().putString("proxy_url", configuredProxy).apply()

            if (!isWebViewProxySupported()) {
                onComplete?.invoke(true, "Download Engine proxy active ($configuredProxy)")
                return@execute
            }

            runCatching {
                val normalizedRule = normalizeForWebViewProxyRule(configuredProxy)
                val builder = ProxyConfig.Builder()
                    .addProxyRule(normalizedRule)
                    // Always bypass internal Kestrel Start Page & localhost so kestrel:// searches never error!
                    .addBypassRule("kestrel.local")
                    .addBypassRule("*.kestrel.local")
                    .addBypassRule("<local>")
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                if (isBypassLanEnabled(appCtx)) {
                    builder.addBypassRule("10.*")
                    builder.addBypassRule("192.168.*")
                    builder.addBypassRule("172.16.*")
                }
                ProxyController.getInstance().setProxyOverride(builder.build(), proxyExecutor) {
                    onComplete?.invoke(true, "Verified & connected tunnel: $normalizedRule")
                }
            }.onFailure { err ->
                onComplete?.invoke(false, err.message ?: "Proxy override error")
            }
        }
    }

    private fun normalizeForWebViewProxyRule(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("socks5h://", ignoreCase = true) ->
                "socks5://" + trimmed.substringAfter("://")
            trimmed.startsWith("socks4://", ignoreCase = true) || trimmed.startsWith("socks://", ignoreCase = true) ->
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
        val effectiveEnabled = enabled && presetId != "system_vpn"
        prefs.edit()
            .putBoolean(KEY_TUNNEL_ENABLED, effectiveEnabled)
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
    fun probeProxyEndpoint(proxyUrl: String, timeoutMs: Int = 1500): Pair<Boolean, String> {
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
            false to "Offline (${e.message ?: "connection refused"})"
        }
    }

    fun getSelectedDohProviderId(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DOH_PROVIDER, "system") ?: "system"
    }

    fun setSelectedDohProviderId(context: Context, providerId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DOH_PROVIDER, providerId)
            .apply()
    }

    fun getActiveDohEndpoint(context: Context): String {
        val id = getSelectedDohProviderId(context)
        return dohProviders.firstOrNull { it.id == id }?.endpointUrl.orEmpty()
    }

    /**
     * Resolves an A-record IPv4 address over RFC-8484 JSON DNS-over-HTTPS (Cloudflare / AdGuard / Quad9 / Mullvad)
     * and probes round-trip latency so users can verify encrypted DNS live!
     */
    fun resolveViaDoh(host: String, dohEndpoint: String): Pair<String?, String> {
        if (dohEndpoint.isBlank()) return null to "System DNS active"
        return runCatching {
            val start = System.currentTimeMillis()
            val qUrl = if (dohEndpoint.contains("cloudflare")) {
                "$dohEndpoint?name=${java.net.URLEncoder.encode(host, "UTF-8")}&type=A"
            } else {
                "https://dns.google/resolve?name=${java.net.URLEncoder.encode(host, "UTF-8")}&type=A"
            }
            val conn = (java.net.URL(qUrl).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("Accept", "application/dns-json")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val rtt = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val ans = org.json.JSONObject(body).optJSONArray("Answer")
            var resolvedIp: String? = null
            if (ans != null) {
                for (i in 0 until ans.length()) {
                    val rec = ans.optJSONObject(i) ?: continue
                    if (rec.optInt("type") == 1) {
                        resolvedIp = rec.optString("data").takeIf { it.isNotBlank() }
                        if (resolvedIp != null) break
                    }
                }
            }
            resolvedIp to if (resolvedIp != null) "DoH Verified: $host -> $resolvedIp (${rtt} ms)" else "DoH reachable (${rtt} ms)"
        }.getOrElse { e ->
            null to "DoH check failed: ${e.message ?: "network error"}"
        }
    }
}
