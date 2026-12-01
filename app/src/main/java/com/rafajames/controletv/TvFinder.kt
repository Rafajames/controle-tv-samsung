package com.rafajames.controletv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Procura TVs no Wi‑Fi: SSDP (Samsung, LG, Roku), mDNS (Android TV / Google TV)
 * e, por garantia, uma varredura por IP nas portas de cada marca (funciona quando o roteador não repassa multicast).
 */
object TvFinder {
    data class Found(val brand: String, val ip: String, val name: String, val location: String? = null)

    /** Bloqueia uns 5 segundos; chamar fora da thread principal. */
    fun find(ctx: Context): List<Found> {
        val found = ConcurrentHashMap<String, Found>()   // chave: ip
        // Marca reconhecida vence o "modo básico" do mesmo aparelho
        fun add(f: Found) { found.merge(f.ip, f) { old, new -> if (old.brand == "basic" && new.brand != "basic") new else old } }
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("controle-tv").apply { setReferenceCounted(false); runCatching { acquire() } }
        try {
            val jobs = listOf(
                thread { runCatching { ssdp(::add) } },
                thread { runCatching { nsd(ctx, ::add) } },
                thread { runCatching { sweep(::add) } },
            )
            jobs.forEach { it.join(9000) }
        } finally { runCatching { lock.release() } }
        Diag.add("[Busca] rede ${localPrefix() ?: "?"}.x · " + (found.values.joinToString { "${it.brand} ${it.name} ${it.ip}" }.ifEmpty { "nenhuma TV respondeu" }))
        return found.values.sortedWith(compareBy({ it.brand }, { it.name }))
    }

    // ---------- SSDP ----------

    private fun ssdp(add: (Found) -> Unit) {
        val targets = listOf("ssdp:all", "roku:ecp", "urn:lge-com:service:webos-second-screen:1",
            "urn:samsung.com:device:RemoteControlReceiver:1", "urn:dial-multiscreen-org:service:dial:1")
        val seen = HashSet<String>()
        MulticastSocket(null).use { s ->
            s.reuseAddress = true; s.bind(InetSocketAddress(0)); s.soTimeout = 400
            // Com dados móveis ligados o Android pode mandar o multicast pela interface errada: fixa na do Wi‑Fi
            runCatching { localIp()?.let { s.networkInterface = NetworkInterface.getByInetAddress(InetAddress.getByName(it)) } }
            val group = InetAddress.getByName("239.255.255.250")
            fun search() = targets.forEach { st ->
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 3\r\nST: $st\r\n\r\n".toByteArray()
                runCatching { s.send(DatagramPacket(msg, msg.size, group, 1900)) }
            }
            val start = System.currentTimeMillis()
            var sent = 0
            val end = start + 6000
            val buf = ByteArray(2048)
            val pool = Executors.newFixedThreadPool(8)
            while (System.currentTimeMillis() < end) {
                if (sent < 3 && System.currentTimeMillis() - start >= sent * 2000L) { search(); sent++ }   // reenvia a cada 2 s
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val ip = p.address.hostAddress ?: continue
                val text = String(p.data, 0, p.length)
                val low = text.lowercase()
                val brand = when {
                    "roku" in low -> "roku"
                    "webos" in low || "lge-com" in low || "lg smart tv" in low -> "lg"
                    "samsung" in low -> "samsung"
                    else -> "other"
                }
                if (!seen.add("$brand$ip")) continue
                val location = Regex("(?im)^location:\\s*(\\S+)").find(text)?.groupValues?.get(1)
                pool.execute {
                    when (brand) {
                        // Outro aparelho: vê pela descrição se é VIDAA ou se aceita o modo básico (volume/DIAL)
                        "other" -> location?.let { describe(ip, it) }?.let(add)
                        // Samsung responde SSDP também em celulares e caixas de som: confirma que é TV
                        "samsung" -> samsungInfo(ip, 1500)?.let { add(Found("samsung", ip, it)) }
                        else -> add(Found(brand, ip, if (brand == "roku") rokuName(ip) ?: Tv.brands[brand]!! else location?.let { friendlyName(it) } ?: Tv.brands[brand]!!))
                    }
                }
            }
            pool.shutdown(); pool.awaitTermination(3, TimeUnit.SECONDS)
        }
    }

    /** Lê a descrição UPnP do aparelho: VIDAA (Hisense/Toshiba) ou TV que aceita o modo básico. */
    private fun describe(ip: String, location: String): Found? = runCatching {
        val c = URL(location).openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 1500
        val dial = c.getHeaderField("Application-URL")
        val xml = c.inputStream.bufferedReader().use { it.readText() }
        val low = xml.lowercase()
        val name = Regex("<friendlyName>([^<]+)</friendlyName>").find(xml)?.groupValues?.get(1)?.replace("&amp;", "&") ?: "TV"
        if (ip == localIp()) return null   // o próprio celular
        when {
            listOf("microsoft", "windows", "iphone", "macbook", "bubbleupnp", "android phone").any { it in low } -> null  // PC/celular, não TV
            "hisense" in low || "vidaa" in low || ("toshiba" in low && open(ip, 36669)) -> Found("vidaa", ip, name)
            "chromecast" in low || "google" in low -> null   // Android/Google TV: achada pelo mDNS
            "mediarenderer" in low || dial != null -> Found("basic", ip, name, location)
            else -> null
        }
    }.getOrNull()

    private fun friendlyName(location: String): String? = runCatching {
        val c = URL(location).openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 1500
        val xml = c.inputStream.bufferedReader().use { it.readText() }
        Regex("<friendlyName>([^<]+)</friendlyName>").find(xml)?.groupValues?.get(1)?.replace("&amp;", "&")
    }.getOrNull()

    /** Nome da TV Samsung (ou null se não for uma TV Samsung). */
    private fun samsungInfo(ip: String, timeout: Int): String? = runCatching {
        val c = URL("http://$ip:8001/api/v2/").openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        val dev = c.inputStream.bufferedReader().use { JSONObject(it.readText()) }.getJSONObject("device")
        if (!dev.optString("type").contains("TV", true)) return null
        dev.optString("name").ifEmpty { dev.optString("modelName") }.replace("[TV] ", "").ifEmpty { "TV Samsung" }
    }.getOrNull()

    // ---------- mDNS: Android TV / Google TV ----------

    private fun nsd(ctx: Context, add: (Found) -> Unit) {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        val queue = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { queue.offer(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        nsd.discoverServices("_androidtvremote2._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        val end = System.currentTimeMillis() + 4500
        while (System.currentTimeMillis() < end) {
            val info = queue.poll(300, TimeUnit.MILLISECONDS) ?: continue
            val done = java.util.concurrent.CountDownLatch(1)
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) { done.countDown() }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    i.host?.hostAddress?.let { add(Found("androidtv", it, i.serviceName)) }
                    done.countDown()
                }
            })
            done.await(2, TimeUnit.SECONDS)
        }
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    // ---------- Varredura por IP (não depende de multicast) ----------

    private fun sweep(add: (Found) -> Unit) {
        val prefix = localPrefix() ?: return
        val me = localIp()
        val pool = Executors.newFixedThreadPool(128)
        for (i in 1..254) if ("$prefix.$i" != me) pool.execute { probe("$prefix.$i", 500)?.let(add) }
        pool.shutdown(); pool.awaitTermination(9, TimeUnit.SECONDS)
    }

    /** Descobre se há uma TV neste IP, olhando as portas de cada marca (confirmando de verdade, não só porta aberta). */
    private fun probe(ip: String, t: Int): Found? {
        samsungInfo(ip, t)?.let { return Found("samsung", ip, it) }
        rokuName(ip, t)?.let { return Found("roku", ip, it) }
        val manual = t >= 1500   // IP digitado: pode testar mais portas; na varredura de 254 IPs, só as mais específicas (rápido)
        if (open(ip, 3001, t) || (manual && open(ip, 3000, t))) return Found("lg", ip, "TV LG")
        if (open(ip, 6466, t) || (manual && open(ip, 6467, t))) return Found("androidtv", ip, "Android TV")
        if (open(ip, 36669, t)) return Found("vidaa", ip, "TV VIDAA")
        return null
    }

    /** Nome da Roku (o que está nas Configurações da TV) ou null se não for Roku. */
    private fun rokuName(ip: String, timeout: Int = 1500): String? = runCatching {
        val c = URL("http://$ip:8060/query/device-info").openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        if (c.responseCode != 200) return null
        val xml = c.inputStream.bufferedReader().use { it.readText() }
        if ("<device-info" !in xml) return null
        fun tag(n: String) = Regex("<$n>([^<]+)</$n>").find(xml)?.groupValues?.get(1)?.replace("&amp;", "&")
        tag("user-device-name") ?: tag("friendly-device-name") ?: tag("model-name")?.let { "Roku $it" } ?: "Roku TV"
    }.getOrNull()

    private fun localPrefix(): String? = localIp()?.substringBeforeLast('.')

    private fun localIp(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .sortedByDescending { it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        ?.hostAddress

    /** IP digitado à mão: descobre a marca pelas portas que a TV responde. */
    fun identify(ip: String): Found? = identifyRaw(ip).also { Diag.add("[IP manual] $ip → ${it?.brand ?: "nenhuma TV respondeu"}") }

    private fun identifyRaw(ip: String): Found? = probe(ip, 1500)

    private fun open(ip: String, port: Int, timeout: Int = 1200) = runCatching { Socket().use { it.connect(InetSocketAddress(ip, port), timeout) }; true }.getOrDefault(false)
}
