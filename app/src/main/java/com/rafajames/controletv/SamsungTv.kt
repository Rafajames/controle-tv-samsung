package com.rafajames.controletv

import android.content.Context
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** Fala com TVs Samsung Tizen (2016+) pela rede local, porta 8002. */
class SamsungTv(ctx: Context, status: (String) -> Unit) : Tv(ctx, status) {

    override val brand = "samsung"
    override val brandName = "Samsung"
    override val hasMouse = true

    @Volatile private var connecting = false
    @Volatile private var pending: String? = null
    @Volatile private var pendingLaunch: Pair<String, String>? = null
    private var ws: WebSocket? = null

    // A TV usa certificado próprio: aceitamos qualquer um (só falamos com a TV da rede local)
    private val client: OkHttpClient = run {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    override fun setIp(newIp: String) {
        if (newIp != ip) prefs.edit().putString("ip", newIp).remove("token").remove("mac").apply()
        disconnect()
    }

    override fun connect() {
        val host = ip ?: return
        if (connected || connecting) return
        connecting = true
        onState?.invoke(State.CONNECTING)
        val token = prefs.getString("token", null)
        status("Conectando…")
        diag("Conectando wss://$host:8002 (${if (token == null) "sem chave: a TV vai pedir Permitir" else "com chave salva"})")
        // O endereço para ligar a TV pela rede vem da própria TV, mesmo antes de ela autorizar
        if (prefs.getString("mac", null) == null) thread { runCatching { learnMac(host) } }
        val name = Base64.encodeToString("Controle TV".toByteArray(), Base64.NO_WRAP)
        val url = "wss://$host:8002/api/v2/channels/samsung.remote.control?name=$name" +
            (token?.let { "&token=$it" } ?: "")
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("event")) {
                    "ms.channel.connect" -> {
                        diag("Conectado")
                        connected = true; connecting = false
                        onState?.invoke(State.CONNECTED)
                        msg.optJSONObject("data")?.optString("token")?.takeIf { it.isNotEmpty() }
                            ?.let { prefs.edit().putString("token", it).apply() }
                        status("Conectado à TV")
                        pending?.let { webSocket.send(it) }; pending = null
                        refreshApps()
                        thread { Thread.sleep(2500); runPendingLaunch() }
                        learnMac(host)
                    }
                    "ed.installedApp.get" -> {
                        val arr = msg.optJSONObject("data")?.optJSONArray("data")
                        if (arr != null) installed = (0 until arr.length()).map {
                            val a = arr.getJSONObject(it)
                            TvApp(a.optString("name"), a.optString("appId"), a.optInt("app_type", 2), a.optString("icon"))
                        }.filter { it.id.isNotEmpty() }.sortedBy { it.name.lowercase() }
                        if (installed.isNotEmpty()) { gotList = true; appsSource = "TV" }
                        runPendingLaunch()
                        // Pede à TV o ícone de cada app que ainda não está guardado no celular
                        installed.filter { it.icon.isNotEmpty() && !iconFile(it.id).exists() }.forEach {
                            webSocket.send(emit("ed.apps.icon", JSONObject().put("iconPath", it.icon)))
                        }
                    }
                    "ed.apps.icon" -> {
                        val d = msg.optJSONObject("data") ?: return
                        val app = installed.firstOrNull { it.icon == d.optString("iconPath") } ?: return
                        val img = d.optString("imageData").ifEmpty { return }
                        runCatching { iconFile(app.id).writeBytes(Base64.decode(img, Base64.DEFAULT)) }
                            .onSuccess { onIcon?.invoke() }
                    }
                    "ms.error" -> lastError = msg.optJSONObject("data")?.optString("message")?.ifEmpty { null } ?: text.take(120)
                    "ms.remote.imeStart" -> onIme?.invoke(true)
                    "ms.remote.imeEnd" -> onIme?.invoke(false)
                    "ms.channel.unauthorized" -> {
                        diag("TV recusou (unauthorized)")
                        connecting = false
                        onState?.invoke(State.FAILED)
                        status("A TV recusou. Toque num botão e aceite o aviso na TV")
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket != ws) return
                diag("Falha: ${Diag.err(t)}" + (response?.let { " · HTTP ${it.code}" } ?: ""))
                connected = false; connecting = false
                onState?.invoke(State.FAILED)
                status("Não achei a TV. Se estiver desligada, toque no botão vermelho para ligar")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket != ws) return
                connected = false; connecting = false
                onState?.invoke(State.OFFLINE)
            }
        })
        // Se a TV não confirmar em 30 s (aviso ignorado ou travado), libera para tentar de novo
        val w = ws
        thread {
            Thread.sleep(30_000)
            if (ws == w && connecting && !connected) {
                diag("Sem confirmação da TV em 30 s")
                connecting = false; w?.cancel(); ws = null
                onState?.invoke(State.FAILED)
                status("A TV não confirmou. Se apareceu um aviso nela, escolha Permitir e toque num botão")
            }
        }
    }

    override fun disconnect() {
        ws?.close(1000, null); ws = null
        connected = false; connecting = false
        onState?.invoke(State.OFFLINE)
    }

    /** cmd: "Click" (apertar e soltar), "Press" (segurar) ou "Release" (soltar). */
    override fun key(k: String, cmd: String) = control(JSONObject()
        .put("Cmd", cmd).put("DataOfCmd", k)
        .put("Option", "false").put("TypeOfRemote", "SendRemoteKey"))

    /** Escreve no campo de texto aberto na TV (navegador, pesquisa…). */
    override fun text(t: String) = control(JSONObject()
        .put("Cmd", Base64.encodeToString(t.toByteArray(), Base64.NO_WRAP))
        .put("DataOfCmd", "base64").put("TypeOfRemote", "SendInputString"))

    /** Move o cursor do mouse da TV (navegador) em pixels relativos. */
    override fun mouseMove(dx: Int, dy: Int) = control(JSONObject().put("Cmd", "Move")
        .put("Position", JSONObject().put("x", dx).put("y", dy).put("Time", System.currentTimeMillis().toString()))
        .put("TypeOfRemote", "ProcessMouseDevice"))

    override fun mouseClick() = control(JSONObject().put("Cmd", "LeftClick").put("TypeOfRemote", "ProcessMouseDevice"))

    /** Confirma o texto e fecha o teclado da TV. */
    override fun textEnd() = control(JSONObject().put("Cmd", "").put("DataOfCmd", "").put("TypeOfRemote", "SendInputEnd"))

    private fun control(params: JSONObject) {
        val msg = JSONObject().put("method", "ms.remote.control").put("params", params).toString()
        if (connected) ws?.send(msg) else { pending = msg; connect() }
    }

    private fun send(k: String) = key(k)

    private fun emit(event: String, data: JSONObject?) = JSONObject().put("method", "ms.channel.emit")
        .put("params", JSONObject().put("event", event).put("to", "host").apply { data?.let { put("data", it) } })
        .toString()

    /** Abre um app na TV. Procura o ID pelo nome na lista da TV; se não achar, usa o ID salvo. */
    override fun launch(name: String, id: String) {
        if (ip == null) { status("Toque em ⚙ para achar a TV no Wi-Fi primeiro"); return }
        pendingLaunch = name to id
        if (connected) runPendingLaunch() else { status("Abrindo $name pela rede…"); connect() }
    }

    @Synchronized private fun runPendingLaunch() {
        val (name, id) = pendingLaunch ?: return
        if (!connected) return
        pendingLaunch = null
        val app = findApp(name)
        val appId = app?.id ?: id.ifEmpty { null }
            ?: knownIds.entries.firstOrNull { norm(name).contains(it.key) }?.value?.first()
        if (appId == null) { status("Não achei \"$name\" na TV. Segure o atalho para escolher o app"); return }
        val type = if (app?.type == 4) "NATIVE_LAUNCH" else "DEEP_LINK"
        thread { openApp(name, appId, type) }
    }


    /**
     * TVs 2021+ ignoram o "ed.apps.launch" do WebSocket; o que funciona é o REST da TV
     * (POST /api/v2/applications/<id>), que responde 200 = abriu, 404 = não instalado.
     */
    private fun openApp(name: String, appId: String, type: String) {
        val host = ip ?: return
        // O código da TV/atalho primeiro; depois os códigos conhecidos desse app (se a TV não mandou a lista)
        val ids = (listOf(appId) + knownIds.entries.filter { norm(name).contains(it.key) }.flatMap { it.value }).distinct()
        var code = -1
        for (id in ids) {
            code = rest("http://$host:8001/api/v2/applications/$id")
            if (code != 200 && code != 404) code = rest("https://$host:8002/api/v2/applications/$id")
            if (code == 200) { status("Abrindo $name"); if (id != appId) onResolved?.invoke(name, id); return }
            if (code != 404) break  // a TV não respondeu ao REST: não adianta testar outros códigos
        }
        when (code) {
            404 -> { status("$name não está instalado nesta TV"); onLaunchFailed?.invoke(name) }
            else -> {
                // TVs mais antigas: método pelo WebSocket
                ws?.send(emit("ed.apps.launch", JSONObject().put("appId", appId).put("action_type", type)))
                status(if (code == -1) "Abrindo $name pelo método antigo (a TV não respondeu ao novo)"
                       else "A TV respondeu $code ao abrir $name; tentei o método antigo")
            }
        }
    }


    /** App conhecido: nome, chave (para casar com o nome do atalho) e códigos possíveis na TV. */
    private class Known(val name: String, val key: String, val ids: List<String>)

    /** Códigos conhecidos de apps em TVs Samsung (nem todos existem em todo modelo/país). */
    private val catalog = listOf(
        Known("Netflix", "netflix", listOf("3201907018807", "11101200001")),
        Known("YouTube", "youtube", listOf("111299001912")),
        Known("Prime Video", "primevideo", listOf("3201910019365", "3201512006785", "org.tizen.ignition")),
        Known("Disney+", "disney", listOf("3201901017640", "3202009021709", "3202204027038", "MCmYXNxgcu.DisneyPlus")),
        Known("Internet", "internet", listOf("org.tizen.browser", "3201907018784")),
        Known("Spotify", "spotify", listOf("3201606009684")),
        Known("Apple TV", "appletv", listOf("3201807016597")),
        Known("Globoplay", "globoplay", listOf("3201908019041", "3201512006897")),
        Known("Max", "max", listOf("3202301029760", "3201601007230")),
        Known("Crunchyroll", "crunchyroll", listOf("3202302030097", "3201710015067")),
        Known("Paramount+", "paramount", listOf("3201710014981", "3202110025305")),
        Known("Pluto TV", "pluto", listOf("3201808016802")),
        Known("Samsung TV Plus", "tvplus", listOf("3201710015037")),
        Known("Deezer", "deezer", listOf("3201608010191")),
        Known("Twitch", "twitch", listOf("3202203026841")),
        Known("Plex", "plex", listOf("3201512006963")),
        Known("Apple Music", "applemusic", listOf("3201908019022")),
        Known("YouTube Kids", "youtubekids", listOf("3201611010983")),
        Known("YouTube TV", "youtubetv", listOf("3201707014489")),
        Known("Tubi", "tubi", listOf("3201504001965")),
        Known("TuneIn", "tunein", listOf("121299000101")),
        Known("Facebook Watch", "facebook", listOf("11091000000")),
        Known("Steam Link", "steam", listOf("3201702011851")),
        Known("Star+", "star", listOf("3202101022562")),
        Known("Telecine", "telecine", listOf("3201704012147")),
        Known("Discovery+", "discovery", listOf("3201803015944", "3202006021105")),
        Known("Amazon Music", "amazonmusic", listOf("3201905018355")),
        Known("SmartThings", "smartthings", listOf("3201710015106")),
        Known("Galeria", "galeria", listOf("3201710015016")),
    )
    private val knownIds = catalog.associate { it.key to it.ids } + ("browser" to listOf("org.tizen.browser", "3201907018784"))

    @Volatile private var gotList = false
    @Volatile private var appsGen = 0

    /**
     * Pede a lista de apps. Se a TV não responder em 3 s, pede de novo;
     * se continuar calada (comum em TVs 2021+), pergunta app por app (sondagem).
     */
    override fun refreshApps() {
        if (!connected) { connect(); return }
        val gen = ++appsGen
        gotList = false
        ws?.send(emit("ed.installedApp.get", null))
        thread {
            Thread.sleep(3000); if (gen != appsGen || gotList) return@thread
            ws?.send(emit("ed.installedApp.get", null))
            Thread.sleep(3000); if (gen != appsGen || gotList) return@thread
            probeApps(gen)
        }
    }

    /** GET /api/v2/applications/<id>: 200 = instalado (com o nome real), 404 = não. */
    private fun probeApps(gen: Int) {
        val host = ip ?: return
        status("Procurando apps na TV…")
        val found = java.util.concurrent.ConcurrentLinkedQueue<TvApp>()
        val answered = java.util.concurrent.atomic.AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(6)
        catalog.forEach { k -> pool.execute {
            for (id in k.ids) {
                var (code, body) = get("http://$host:8001/api/v2/applications/$id")
                if (code != 200 && code != 404) get("https://$host:8002/api/v2/applications/$id").let { code = it.first; body = it.second }
                if (code == 200 || code == 404) answered.set(true)
                if (code == 200) {
                    val name = runCatching { JSONObject(body).optString("name") }.getOrNull()?.ifEmpty { null } ?: k.name
                    val own = runCatching { JSONObject(body).optString("icon") }.getOrNull().orEmpty()
                    // Caminho padrão que a Samsung usa para o ícone de cada app
                    val path = own.ifEmpty { "/opt/share/webappservice/apps_icon/FirstScreen/$id/250x250.png" }
                    found.add(TvApp(name, id, 2, path)); break
                }
            }
        } }
        pool.shutdown()
        pool.awaitTermination(40, TimeUnit.SECONDS)
        if (gen != appsGen || gotList) return
        if (found.isEmpty()) {
            appsSource = "nenhuma"
            status(if (answered.get()) "A TV não tem nenhum dos apps conhecidos" else "A TV não respondeu à busca de apps")
            return
        }
        installed = found.distinctBy { it.id }.sortedBy { it.name.lowercase() }
        appsSource = "sondagem"
        status("Encontrei ${installed.size} apps na TV")
        onIcon?.invoke()  // redesenha os atalhos
        runPendingLaunch()
        fetchIcons(host)
    }

    /** Tenta buscar o ícone real de cada app (TVs que não entregam a lista completa). Anota o resultado no diagnóstico. */
    private fun fetchIcons(host: String) {
        val todo = installed.filter { it.icon.isNotEmpty() && !iconFile(it.id).exists() }
        if (todo.isEmpty()) return
        diag("Ícones: pedindo ${todo.size} à TV (caminho ${todo.first().icon})")
        todo.forEach { ws?.send(emit("ed.apps.icon", JSONObject().put("iconPath", it.icon))) }
        thread {
            Thread.sleep(6000)
            val got = todo.count { iconFile(it.id).exists() }
            diag("Ícones: $got de ${todo.size} recebidos pelo WebSocket")
            if (got > 0) return@thread
            // Plano B: o mesmo caminho por HTTP, nas portas da TV
            val a = todo.first()
            val urls = listOf(
                "http://$host:8001/api/v2/applications/${a.id}/icon",
                "http://$host:8001${a.icon}",
                "https://$host:8002${a.icon}",
                "http://$host:7676${a.icon}"
            )
            for (u in urls) {
                val r = runCatching { client.newCall(Request.Builder().url(u).get().build()).execute().use { it.code to it.body?.bytes() } }
                    .getOrNull()
                val ok = r != null && r.first == 200 && (r.second?.size ?: 0) > 200
                diag("Ícones HTTP ${u.substringAfter("//").substringBefore("/")}${u.substringAfter("//").substringAfter("/", "").let { "/" + it.take(40) }} → ${r?.first ?: "sem resposta"}${if (ok) " (${r!!.second!!.size} bytes)" else ""}")
                if (ok) {
                    todo.forEach { t ->
                        val url = u.replace(a.id, t.id).replace(a.icon, t.icon)
                        runCatching { client.newCall(Request.Builder().url(url).get().build()).execute().use { x ->
                            if (x.code == 200) x.body?.bytes()?.takeIf { it.size > 200 }?.let { iconFile(t.id).writeBytes(it) } } }
                    }
                    onIcon?.invoke(); return@thread
                }
            }
            diag("Ícones: a TV não entregou nenhum. Vou usar os ícones do app")
        }
    }

    /** GET; devolve (código HTTP, corpo) ou (-1, "") se não conectou. */
    private fun get(url: String): Pair<Int, String> = runCatching {
        client.newCall(Request.Builder().url(url).get().build()).execute().use { it.code to (it.body?.string() ?: "") }
    }.getOrDefault(-1 to "")

    /** POST vazio; devolve o código HTTP ou -1 se não conectou. */
    private fun rest(url: String): Int = runCatching {
        client.newCall(Request.Builder().url(url).post(ByteArray(0).toRequestBody()).build())
            .execute().use { it.code }
    }.getOrDefault(-1)


    /** Ligado: desliga. Desligado: manda Wake-on-LAN e tenta conectar. */
    override fun power() {
        if (connected) { send("KEY_POWER"); return }
        val mac = prefs.getString("mac", null)
        if (mac == null) {
            status("Ligue a TV pelo controle normal uma vez com o app aberto, para eu aprender o endereço dela")
            return
        }
        status("Ligando a TV…")
        thread {
            wake(mac)
            repeat(8) {
                Thread.sleep(2500)
                if (connected) return@thread
                connect()
            }
        }
    }

    /** Modelo da TV e se ela aceita comando de voz (vem da própria TV). */

    private fun learnMac(host: String) {
        val dev = info(host, 3000)?.optJSONObject("device") ?: return
        model = dev.optString("modelName").ifEmpty { null }
        voiceSupport = dev.optString("VoiceSupport").takeIf { it.isNotEmpty() }?.toBoolean()
        dev.optString("wifiMac").takeIf { it.count { c -> c == ':' } == 5 }
            ?.let { prefs.edit().putString("mac", it).apply() }
    }

    private fun info(host: String, timeout: Int): JSONObject? = runCatching {
        val c = URL("http://$host:8001/api/v2/").openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        c.inputStream.bufferedReader().use { JSONObject(it.readText()) }.also { c.disconnect() }
    }.getOrNull()?.takeIf { it.has("device") }

    /** Procura a TV na rede Wi-Fi (bloqueante; chamar fora da thread principal). */
    override fun scan(): String? {
        val prefix = localPrefix() ?: return null
        val found = AtomicReference<String?>()
        val pool = Executors.newFixedThreadPool(64)
        for (i in 1..254) pool.execute {
            if (found.get() == null && info("$prefix.$i", 700) != null) found.compareAndSet(null, "$prefix.$i")
        }
        pool.shutdown()
        pool.awaitTermination(20, TimeUnit.SECONDS)
        return found.get()?.also { setIp(it) }
    }

    private fun localPrefix(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .sortedByDescending { it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        ?.hostAddress?.substringBeforeLast('.')
}
