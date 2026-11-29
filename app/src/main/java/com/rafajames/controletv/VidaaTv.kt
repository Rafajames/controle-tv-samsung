package com.rafajames.controletv

import android.content.Context
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/**
 * VIDAA (Hisense, Semp Toshiba e alguns Philco): MQTT na porta 36669.
 * Tenta com TLS e, se a TV não aceitar, sem TLS. Na primeira vez a TV mostra um código de 4 números.
 */
class VidaaTv(ctx: Context, status: (String) -> Unit) : Tv(ctx, status) {
    override val brand = "vidaa"
    override val brandName = "VIDAA"

    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var client: MqttClient? = null
    @Volatile private var connecting = false
    @Volatile private var pending: (() -> Unit)? = null
    private val replies = LinkedBlockingQueue<JSONObject>()
    private val codes = LinkedBlockingQueue<String>()
    private val topic = "XX:XX:XX:XX:XX:XY\$normal"

    private val keys = mapOf(
        "KEY_UP" to "KEY_UP", "KEY_DOWN" to "KEY_DOWN", "KEY_LEFT" to "KEY_LEFT", "KEY_RIGHT" to "KEY_RIGHT",
        "KEY_ENTER" to "KEY_OK", "KEY_RETURN" to "KEY_RETURNS", "KEY_HOME" to "KEY_HOME", "KEY_MENU" to "KEY_MENU",
        "KEY_VOLUP" to "KEY_VOLUMEUP", "KEY_VOLDOWN" to "KEY_VOLUMEDOWN", "KEY_MUTE" to "KEY_MUTE",
        "KEY_CHUP" to "KEY_CHANNELUP", "KEY_CHDOWN" to "KEY_CHANNELDOWN", "KEY_POWER" to "KEY_POWER",
        "KEY_PLAY" to "KEY_PLAY", "KEY_PAUSE" to "KEY_PAUSE", "KEY_REWIND" to "KEY_BACK", "KEY_FF" to "KEY_FORWARDS",
        "KEY_STOP" to "KEY_STOP", "KEY_INFO" to "KEY_EXIT", "KEY_SOURCE" to "KEY_INPUT",
    ) + (0..9).associate { "KEY_$it" to "KEY_$it" }

    private val paired get() = prefs.getBoolean("vidaaPaired_$ip", false)

    override fun connect() {
        val host = ip ?: return
        if (connected || connecting) return
        connecting = true
        state(State.CONNECTING); status("Conectando…")
        worker.execute {
            val c = listOf(true, false).firstNotNullOfOrNull { tls -> open(host, tls) }
            if (c == null) { connecting = false; state(State.FAILED); status("Não achei a TV. Ela está ligada e no mesmo Wi‑Fi?"); return@execute }
            client = c
            if (!paired && !authorize()) { connecting = false; runCatching { c.disconnect() }; client = null; state(State.FAILED); return@execute }
            connecting = false; state(State.CONNECTED); status("Conectado à TV"); diag("Conectado")
            refreshApps()
            pending?.invoke(); pending = null
        }
    }

    private fun open(host: String, tls: Boolean): MqttClient? = try {
        diag("Abrindo ${if (tls) "ssl" else "tcp"}://$host:36669")
        val c = MqttClient("${if (tls) "ssl" else "tcp"}://$host:36669", "ControleTV/" + UUID.randomUUID(), MemoryPersistence())
        val opt = MqttConnectOptions().apply {
            userName = "hisenseservice"; password = "multimqttservice".toCharArray()
            connectionTimeout = 5; keepAliveInterval = 30; isCleanSession = true
            if (tls) {
                socketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }.socketFactory
                isHttpsHostnameVerificationEnabled = false
            }
        }
        c.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) {
                diag("Conexão perdida: ${Diag.err(cause)}"); client = null; state(State.OFFLINE)
            }
            override fun messageArrived(t: String, m: MqttMessage) {
                runCatching { JSONObject(String(m.payload)) }.getOrNull()?.let { replies.offer(it) }
            }
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        c.connect(opt)
        c.subscribe("/remoteapp/mobile/$topic/#")
        diag("Conexão aberta (${if (tls) "com" else "sem"} TLS)")
        c
    } catch (e: Exception) { diag("Falha: ${Diag.err(e)}"); null }

    /** A TV mostra 4 números; o app pede ao usuário (onNeedCode → submitCode). */
    private fun authorize(): Boolean {
        replies.clear(); codes.clear()
        call("ui_service", "gettvstate", "")
        diag("Pedido de autorização enviado: a TV deve mostrar um código")
        status("Digite o código que apareceu na TV")
        onNeedCode?.invoke()
        val code = codes.poll(3, TimeUnit.MINUTES)?.trim()
        if (code.isNullOrEmpty()) { status("Sem código: toque num botão para tentar de novo"); return false }
        replies.clear()
        call("ui_service", "authenticationcode", JSONObject().put("authNum", code).toString())
        val r = replies.poll(8, TimeUnit.SECONDS)
        val ok = r?.optInt("result", 0) == 1
        diag(if (ok) "Código aceito" else "Código recusado (${r ?: "sem resposta"})")
        if (ok) prefs.edit().putBoolean("vidaaPaired_$ip", true).apply() else status("Código errado. Toque num botão para tentar de novo")
        return ok
    }

    override fun submitCode(code: String) { codes.offer(code) }

    private fun call(service: String, action: String, payload: String) {
        val c = client ?: return
        runCatching { c.publish("/remoteapp/tv/$service/$topic/actions/$action", MqttMessage(payload.toByteArray()).apply { qos = 0 }) }
            .onFailure { diag("Falha ao enviar $action: ${Diag.err(it)}") }
    }

    private fun whenReady(action: () -> Unit) { if (connected) worker.execute(action) else { pending = action; connect() } }

    override fun key(k: String, cmd: String) {
        if (cmd == "Release") return
        val name = keys[k] ?: return
        whenReady { call("remote_service", "sendkey", name) }
    }

    override fun text(t: String) { status("O teclado ainda não funciona em TV VIDAA") }

    override fun refreshApps() {
        installed = apps.map { TvApp(it.first, it.second, 2, "") }
        appsSource = "lista padrão"
        onIcon?.invoke()
    }

    private val apps = listOf("Netflix" to "com.netflix.ninja", "YouTube" to "com.google.android.youtube.tv",
        "Prime Video" to "com.amazon.amazonvideo.livingroom", "Disney+" to "com.disney.disneyplus")

    override fun launch(name: String, id: String) {
        val pkg = id.takeIf { it.contains('.') } ?: findApp(name)?.id
            ?: apps.firstOrNull { norm(name).contains(norm(it.first)) }?.second
        if (pkg == null) { status("Não sei abrir \"$name\" nesta TV"); onLaunchFailed?.invoke(name); return }
        whenReady {
            status("Abrindo $name")
            call("ui_service", "launchapp", JSONObject().put("appIcon", "").put("appId", "").put("has_detail_page", 0)
                .put("isLocalApp", 1).put("name", name).put("storeType", 0).put("type", 0).put("url", pkg).put("urlType", 0).toString())
        }
    }

    override fun power() { if (connected) worker.execute { call("remote_service", "sendkey", "KEY_POWER") } else status("A TV VIDAA só desliga pelo app; para ligar use o controle dela") }

    override fun disconnect() {
        val c = client; client = null; connecting = false
        worker.execute { runCatching { c?.disconnect(); c?.close() } }
        state(State.OFFLINE)
    }
}
