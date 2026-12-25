package com.music.bitchord.data.sources

import android.security.NetworkSecurityPolicy
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.sources.module.ModuleSandboxPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Whether BitChord will send plain HTTP to [url]'s host, for the addresses a
 * person types in themselves: addons, WebDAV, a Resonance server.
 *
 * Prod builds refuse public cleartext in the manifest. Android's
 * network-security config can name hosts but not address ranges, so LAN
 * addresses such as 192.168.x.x are carried by [LanCleartextBridge] over
 * loopback. The line drawn here is:
 *
 *  - dev builds: any host, as before;
 *  - prod builds: only this phone (localhost, 127.0.0.1) and private-network
 *    addresses (192.168/16, 10/8, 172.16/12, 100.64/10 as Tailscale uses, IPv6
 *    unique-local), and `.local` names. Never link-local, and never a public
 *    host, where plain HTTP would put the traffic, and any addon token with
 *    it, on the open internet.
 */
internal fun cleartextPermitted(url: String): Boolean {
    val host = url.trim().toHttpUrlOrNull()?.host ?: return true
    val local = isLocalNetworkHost(host)
    if (BuildConfig.FLAVOR != "dev" && !local) return false
    val platform = runCatching { NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host) }
        .getOrDefault(true)
    if (platform) return true
    // Platform blocks this host. Local-network HTTP is still allowed when the
    // loopback bridge can carry it; public HTTP stays blocked.
    return local && LanCleartextBridge.isRunning
}

/**
 * This phone, an address on the local network, or a `.local` (mDNS) name such
 * as `nas.local`, which only ever resolves on the local network. Never a
 * public host, and never link-local.
 */
internal fun isLocalNetworkHost(host: String): Boolean {
    val h = host.lowercase().trimEnd('.')
    if (h.endsWith(".local") && ModuleSandboxPolicy.ipLiteral(h) == null) return true
    return ModuleSandboxPolicy.isLocalOrPrivateHost(h) && !ModuleSandboxPolicy.isLinkLocal(h)
}
