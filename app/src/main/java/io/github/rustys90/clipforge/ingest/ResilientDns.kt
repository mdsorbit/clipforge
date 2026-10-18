package io.github.rustys90.clipforge.ingest

import android.util.Log
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * DNS that survives a broken system resolver.
 *
 * Some phones/networks fail to resolve YouTube's hosts
 * (youtubei.googleapis.com, *.googlevideo.com) — seen in the wild as
 * "Unable to resolve host", EAI_NONAME, or aria2c exit code 19. Typical
 * culprits: a VPN, a Private DNS setting, or a firewall/ad-block app
 * (RethinkDNS, NetGuard, …) filtering the app's traffic.
 *
 * Strategy: try the system resolver first (fastest, respects local
 * network), and on [UnknownHostException] fall back to DNS-over-HTTPS
 * via Cloudflare. The DoH endpoint is bootstrapped with literal IPs so
 * it needs no working system DNS of its own.
 */
internal object ResilientDns : Dns {
    private const val TAG = "ResilientDns"

    private val dohHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val doh: DnsOverHttps by lazy {
        DnsOverHttps.Builder()
            .client(dohHttpClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            // Literal IPs: no system DNS needed to reach the DoH server.
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1"),
            )
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        return try {
            Dns.SYSTEM.lookup(hostname)
        } catch (systemFailure: UnknownHostException) {
            Log.w(TAG, "System DNS failed for $hostname, trying DNS-over-HTTPS", systemFailure)
            try {
                doh.lookup(hostname)
            } catch (dohFailure: Exception) {
                Log.e(TAG, "DNS-over-HTTPS also failed for $hostname", dohFailure)
                // Surface the original system failure; it names the host.
                throw systemFailure
            }
        }
    }

    /** True when an error message smells like a DNS resolution failure. */
    fun looksLikeDnsFailure(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val m = message.lowercase()
        return m.contains("unable to resolve host")
            || m.contains("unknownhost")
            || m.contains("no address associated")
            || m.contains("name resolution")
            || m.contains("eai_noname")
            || m.contains("nodename nor servname")
            || m.contains("aria2c exited with code 19")
    }
}
