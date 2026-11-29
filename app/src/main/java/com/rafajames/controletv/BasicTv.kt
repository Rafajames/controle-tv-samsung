package com.rafajames.controletv

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.util.concurrent.Executors

/**
 * Modo básico: qualquer TV/aparelho que responda aos padrões abertos UPnP (volume e mudo)
 * e DIAL (abrir YouTube e Netflix). Sem direcional — é o "plano B" para marcas não suportadas.
 */
class BasicTv(ctx: Context, status: (String) -> Unit) : Tv(ctx, status) {
    override val brand = "basic"
    override val brandName = "Modo básico"

    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var renderUrl: String? = null   // controle de volume (RenderingControl)
    @Volatile private var dialUrl: String? = null     // abrir apps (DIAL)
    private val location get() = prefs.getString("location", null)

    override fun connect() {
        if (connected) return
        state(State.CONNECTING)
        worker.execute {
            val loc = location
            if (loc == null) { diag("Sem endereço de descrição da TV"); state(State.FAILED); return@execute }
            runCatching {
                lanClient.newCall(Request.Builder().url(loc).build()).execute().use { r ->
                    dialUrl = r.header("Application-URL")?.trimEnd('/')
                    val xml = r.body?.string().orEmpty()
                    model = Regex("<modelName>([^<]+)</modelName>").find(xml)?.groupValues?.get(1)
                    val svc = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { it.groupValues[1] }
                        .firstOrNull { it.contains("RenderingControl") }
                    renderUrl = svc?.let { Regex("<controlURL>([^<]+)</controlURL>").find(it)?.groupValues?.get(1) }?.let { URL(URL(loc), it).toString() }
                }
            }.onFailure { diag("Falha ao ler $loc: ${Diag.err(it)}") }
            diag("Modo básico: volume ${if (renderUrl != null) "sim" else "não"} · abrir apps ${if (dialUrl != null) "sim" else "não"}")
            if (renderUrl == null && dialUrl == null) { state(State.FAILED); status("Esta TV não aceita controle pela rede"); return@execute }
            state(State.CONNECTED)
            status(if (renderUrl != null) "Modo básico: volume e abrir apps (sem direcional)" else "Modo básico: só abrir apps")
            refreshApps()
        }
    }

    override fun disconnect() { connected = false; state(State.OFFLINE) }

    private fun soap(action: String, args: String): String? = runCatching {
        val url = renderUrl ?: return null
        val body = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1"><InstanceID>0</InstanceID><Channel>Master</Channel>$args</u:$action></s:Body></s:Envelope>"""
        lanClient.newCall(Request.Builder().url(url)
            .header("SOAPAction", "\"urn:schemas-upnp-org:service:RenderingControl:1#$action\"")
            .post(body.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType())).build()).execute().use { it.body?.string() }
    }.getOrNull()

    override fun key(k: String, cmd: String) {
        if (cmd == "Release") return
        if (!connected) { connect(); return }
        worker.execute {
            when (k) {
                "KEY_VOLUP", "KEY_VOLDOWN" -> {
                    val v = soap("GetVolume", "")?.let { Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(it)?.groupValues?.get(1)?.toInt() }
                    if (v == null) { status("Esta TV não deixou mudar o volume"); return@execute }
                    soap("SetVolume", "<DesiredVolume>${(v + if (k == "KEY_VOLUP") 1 else -1).coerceIn(0, 100)}</DesiredVolume>")
                }
                "KEY_MUTE" -> {
                    val m = soap("GetMute", "")?.contains("<CurrentMute>1</CurrentMute>") ?: false
                    soap("SetMute", "<DesiredMute>${if (m) 0 else 1}</DesiredMute>")
                }
                else -> status("Esta TV só aceita volume e abrir apps (modo básico)")
            }
        }
    }

    override fun text(t: String) { status("Esta TV não aceita texto pela rede (modo básico)") }

    override fun refreshApps() {
        val base = dialUrl ?: run { installed = emptyList(); return }
        worker.execute {
            installed = listOf("YouTube", "Netflix").filter { name ->
                runCatching { lanClient.newCall(Request.Builder().url("$base/$name").build()).execute().use { it.code == 200 } }.getOrDefault(false)
            }.map { TvApp(it, it, 2, "") }
            appsSource = "TV"
            onIcon?.invoke()
        }
    }

    override fun launch(name: String, id: String) {
        val base = dialUrl ?: run { status("Esta TV não abre apps pela rede"); return }
        val app = if (norm(name).contains("netflix")) "Netflix" else if (norm(name).contains("youtube")) "YouTube" else null
        if (app == null) { status("No modo básico só dá para abrir YouTube e Netflix"); return }
        worker.execute {
            val code = runCatching {
                lanClient.newCall(Request.Builder().url("$base/$app").post(ByteArray(0).toRequestBody()).build()).execute().use { it.code }
            }.getOrDefault(-1)
            status(if (code in 200..201) "Abrindo $app" else "A TV não abriu $app")
        }
    }

    override fun power() { status("No modo básico não dá para ligar/desligar a TV") }
}
