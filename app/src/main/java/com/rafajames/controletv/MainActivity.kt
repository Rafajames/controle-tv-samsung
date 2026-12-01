package com.rafajames.controletv

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.animation.AnimatorInflater
import android.os.Build
import android.app.PendingIntent
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.RadioButton
import android.widget.RadioGroup
import android.content.ActivityNotFoundException
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.DragEvent
import android.os.SystemClock
import android.widget.CheckBox
import android.widget.ImageButton
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import java.text.Normalizer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private companion object {
        const val SPEECH_COMMAND = 1; const val SPEECH_TEXT = 2
        const val ACTION_INSTALLED = "com.rafajames.controletv.INSTALLED"
        /** Versões publicadas pelo GitHub Actions (o repositório precisa ser público). */
        const val RELEASES = "https://github.com/Rafajames/controle-tv-samsung/releases"
        const val RELEASES_API = "https://api.github.com/repos/Rafajames/controle-tv-samsung/releases/latest"
    }

    private lateinit var tv: Tv
    private lateinit var status: Banner
    private lateinit var ir: IrRemote
    private lateinit var appsRow: LinearLayout
    private val prefs by lazy { getSharedPreferences("tv", MODE_PRIVATE) }
    private var irMode: Boolean
        get() = ir.available && prefs.getBoolean("ir", true)
        set(v) { prefs.edit().putBoolean("ir", v).apply() }
    private val handler = Handler(Looper.getMainLooper())
    private val repeatKeys = setOf("KEY_VOLUP", "KEY_VOLDOWN", "KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT", "KEY_REWIND", "KEY_FF")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = Banner(findViewById(R.id.banner))
        tv = Tv.create(this, tvStatus)
        bindTv()
        ir = IrRemote(this)
        appsRow = findViewById(R.id.apps)
        wire(findViewById(R.id.root))
        findViewById<View>(R.id.settings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.power).setOnClickListener { buzz(Buzz.HEAVY); powerKey() }
        findViewById<View>(R.id.more).setOnClickListener { buzz(); showMore() }
        findViewById<View>(R.id.keyboard).setOnClickListener { buzz(); showKeyboard() }
        findViewById<View>(R.id.padToggle).setOnClickListener { buzz(); showTouchPad(findViewById<View>(R.id.touchpad).visibility != View.VISIBLE) }
        findViewById<View>(R.id.appsEdit).setOnClickListener { buzz(); showApps() }
        applyTheme()
        fitDpad()
        findViewById<View>(R.id.playPause).setOnClickListener {
            buzz()
            val playing = prefs.getBoolean("playing", true)
            press(if (playing) "KEY_PAUSE" else "KEY_PLAY")
            prefs.edit().putBoolean("playing", !playing).apply()
        }
        setupTouchPad()
        if (Build.VERSION.SDK_INT >= 33 && prefs.getBoolean("notif", true) && !prefs.getBoolean("askedNotif", false) &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("askedNotif", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 9)
        }
        findViewById<View>(R.id.statusPill).setOnClickListener { buzz(); showConnection() }
        voiceButton(findViewById(R.id.voice))
        // Uma vez: atalhos iguais aos apps da TV (sai o Xbox, entram YouTube, TV Plus e Browser)
        if (!prefs.getBoolean("appsV2", false)) prefs.edit().putString("apps", defaultApps).putBoolean("appsV2", true).apply()
        renderApps()
        applyMode()
        // Aviso automático de versão nova, no máximo uma vez por dia
        if (System.currentTimeMillis() - prefs.getLong("lastUpdateCheck", 0) > 24 * 3600_000L) checkUpdate(silent = true)
        if (!irMode && tv.ip == null) scan()
    }

    private fun applyMode() {
        paintSegment()
        if (irMode) tv.disconnect() else tv.connect()
        refreshPill(null)
    }

    // ---------- TV escolhida (Samsung, LG, Roku ou Android TV) ----------

    private val tvStatus: (String) -> Unit = { msg ->
        // "Conectando…" e "Conectado" já aparecem na bolinha do topo; TV desligada vira um aviso curto
        val offline = msg.startsWith("Não achei") || msg.contains("desligada") || msg.contains("não respondeu")
        val recent = System.currentTimeMillis() - lastPressAt < 10_000
        if (msg != "Conectando…" && msg != "Conectado à TV" && (!offline || recent))
            runOnUiThread { status.text = if (offline) "TV desligada ou fora do Wi‑Fi" else msg }
    }

    /** Liga os avisos da TV atual à tela. */
    private fun bindTv() {
        tv.onState = { st -> runOnUiThread { refreshPill(st) } }
        tv.onIcon = { runOnUiThread { scheduleRenderApps() } }
        tv.onLaunchFailed = { name -> runOnUiThread { relink(name) } }
        // Um código conhecido funcionou: o atalho passa a usar esse código
        tv.onResolved = { name, id -> runOnUiThread {
            val list = loadApps(); val i = list.indexOfFirst { it.name == name }
            if (i >= 0 && list[i].id != id) { list[i] = list[i].copy(id = id); saveApps(list) }
        } }
        tv.onIme = { open -> runOnUiThread { tvKeyboardOpen = open; if (open && resumed) showKeyboard() else if (!open) keyboardDialog?.dismiss() } }
        tv.onNeedCode = { runOnUiThread { askPairCode() } }
    }

    /** Troca para outra TV (de qualquer marca) e conecta. */
    private fun useTv(f: TvFinder.Found) {
        tv.disconnect()
        prefs.edit().putString("brand", f.brand).putString("tvName", customName(f.ip) ?: f.name).putString("location", f.location).apply()
        tv = Tv.create(this, tvStatus)
        bindTv()
        tv.setIp(f.ip)
        if (irMode) irMode = false
        Diag.add("[App] TV escolhida: ${f.brand} ${f.name} ${f.ip}")
        status.text = "Conectando a ${f.name}…"
        applyMode()
        renderApps()
    }

    /** Nome dado pelo usuário a uma TV (por IP), para distinguir várias TVs da mesma marca. */
    private fun customName(ip: String) = prefs.getString("name_$ip", null)?.ifBlank { null }

    private fun renameTv(ip: String, current: String, done: () -> Unit = {}) {
        val input = EditText(this).apply { hint = "Ex.: TV da sala"; isSingleLine = true; setText(current); setSelection(current.length) }
        AlertDialog.Builder(this).setTitle("Nome da TV ($ip)")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("Salvar") { _, _ ->
                val n = input.text.toString().trim()
                prefs.edit().apply { if (n.isEmpty()) remove("name_$ip") else putString("name_$ip", n) }.apply()
                if (ip == tv.ip && n.isNotEmpty()) { prefs.edit().putString("tvName", n).apply(); refreshPill(null) }
                done()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private val tvLabel get() = tv.tvName ?: tv.model ?: "TV ${tv.brandName}"

    /** Android TV / Google TV: o código de 6 letras/números que aparece na tela da TV. */
    private fun askPairCode() {
        if (isFinishing) return
        val input = EditText(this).apply {
            hint = "Ex.: 4A7F2C"; isSingleLine = true; textSize = 22f; gravity = android.view.Gravity.CENTER
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(android.text.InputFilter.LengthFilter(6), android.text.InputFilter.AllCaps())
        }
        AlertDialog.Builder(this).setTitle("Código da TV")
            .setMessage("Digite o código que apareceu na tela da TV.")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("Parear") { _, _ -> tv.submitCode(input.text.toString()) }
            .setNegativeButton("Cancelar") { _, _ -> tv.submitCode("") }
            .setCancelable(false).show()
        input.requestFocus()
    }

    /** Escolher TV: lista o que respondeu no Wi‑Fi (todas as marcas). */
    private fun showTvPicker(list: List<TvFinder.Found>) {
        if (isFinishing) return
        val p = pal; val d1 = dp(1); val acc = accent
        lateinit var dialog: AlertDialog
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(20))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(p.sheet); val r = dp(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        box.addView(View(this).apply { background = Themes.solid((p.muted and 0x00FFFFFF) or 0x66000000, dp(2).toFloat()) },
            LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = dp(12) })
        box.addView(TextView(this).apply { text = "Escolher TV"; textSize = 20f; setTextColor(p.text); typeface = android.graphics.Typeface.DEFAULT_BOLD })
        box.addView(TextView(this).apply {
            textSize = 12f; setTextColor(p.muted)
            text = if (list.isEmpty()) "Nenhuma TV respondeu. Confira se ela está ligada e no mesmo Wi‑Fi."
                else "${list.size} encontrada(s) no Wi‑Fi · segure uma TV para dar um nome"
        })
        list.forEach { f ->
            val current = !irMode && f.ip == tv.ip && f.brand == tv.brand
            box.addView(LinearLayout(this).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12))
                background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, p.panel).apply {
                    cornerRadius = dp(18).toFloat(); setStroke(if (current) dp(2) else d1, if (current) acc else p.edge)
                }
                addView(android.widget.ImageView(context).apply {
                    setImageResource(R.drawable.ic_input); imageTintList = csl(if (current) acc else p.text)
                    scaleType = android.widget.ImageView.ScaleType.CENTER; background = Themes.glass(p.btn, p.edge, dp(14).toFloat(), d1)
                }, LinearLayout.LayoutParams(dp(46), dp(46)))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(8), 0)
                    addView(TextView(context).apply { text = customName(f.ip) ?: f.name; textSize = 15f; setTextColor(p.text); typeface = android.graphics.Typeface.DEFAULT_BOLD })
                    addView(TextView(context).apply { text = "${Tv.brands[f.brand]} · ${f.ip}"; textSize = 12f; setTextColor(p.muted) })
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(context).apply { text = if (current) "Conectada" else "Conectar"; textSize = 13f; setTextColor(acc); typeface = android.graphics.Typeface.DEFAULT_BOLD })
                setOnClickListener { buzz(); dialog.dismiss(); if (!current) useTv(f) }
                setOnLongClickListener { buzz(); dialog.dismiss(); renameTv(f.ip, customName(f.ip) ?: f.name) { showTvPicker(list) }; true }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        fun action(label: String, click: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; setTextColor(p.text); textSize = 15f
            background = Themes.pressable(p, p.btn, dp(16).toFloat(), d1); minHeight = dp(50)
            setOnClickListener { buzz(); dialog.dismiss(); click() }
        }
        box.addView(action("Procurar de novo") { scan() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        tv.ip?.let { cur -> box.addView(action("Renomear a TV atual") { renameTv(cur, tv.tvName ?: "") }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }) }
        box.addView(action("Digitar IP manualmente") { askIp() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        if (ir.available) box.addView(action(if (irMode) "Voltar para o Wi‑Fi" else "Usar infravermelho (sem Wi‑Fi)") {
            if (irMode) { irMode = false; applyMode() } else showConnection()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dialog = AlertDialog.Builder(this).setView(android.widget.ScrollView(this).apply { addView(box) }).create()
        dialog.window?.apply { setGravity(android.view.Gravity.BOTTOM); setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)) }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ---------- Tema (visual cristal) ----------

    private var pal: Palette = Themes.branco
    private val accent get() = pal.accents[prefs.getInt("accent", 0).coerceIn(0, 3)]
    private fun csl(c: Int) = android.content.res.ColorStateList.valueOf(c)

    private fun currentPalette(): Palette {
        if (prefs.getBoolean("themeAuto", false)) {
            val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            return if (night) Themes.cristal else Themes.branco
        }
        return Themes.byName(prefs.getString("theme", null))
    }

    /** Pinta a tela inteira com o tema escolhido (Configurações › Aparência). */
    private fun applyTheme() {
        pal = currentPalette()
        val p = pal; val d1 = dp(1); val acc = accent
        val lift = { v: View, z: Int -> v.elevation = if (p.raised) dp(z).toFloat() else 0f }
        findViewById<View>(R.id.screen).background = CrystalBackground(p)
        window.statusBarColor = p.base; window.navigationBarColor = p.base
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (p.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        listOf(R.id.ctrlPanel to 26, R.id.appsPanel to 24).forEach { (id, r) ->
            findViewById<View>(id).background = Themes.glass(p.panel, p.edge, dp(r).toFloat(), d1)
        }
        findViewById<View>(R.id.statusPill).background = Themes.pressable(p, p.panel, dp(24).toFloat(), d1)
        listOf(R.id.volPill, R.id.chPill).forEach { findViewById<View>(it).apply { background = Themes.glass(p.btn, p.edge, dp(32).toFloat(), d1); lift(this, 3) } }
        listOf(R.id.power, R.id.settings, R.id.mute, R.id.more, R.id.padToggle, R.id.keyboard,
            R.id.source, R.id.voice, R.id.back, R.id.home, R.id.playPause).forEach {
            findViewById<View>(it).apply { background = Themes.pressable(p, p.btn, -1f, d1); lift(this, 3) }
        }
        findViewById<View>(R.id.dpad).apply { background = Themes.glass(p.ring, p.edge, -1f, d1); lift(this, 6) }
        findViewById<Button>(R.id.ok).apply { background = Themes.pressable(p, p.ok, -1f, d1); setTextColor(p.text); lift(this, 4) }
        tintTree(findViewById(R.id.root), p)
        findViewById<ImageButton>(R.id.power).imageTintList = csl(0xFFFF4D4D.toInt())
        findViewById<ImageButton>(R.id.home).imageTintList = csl(acc)
        findViewById<TextView>(R.id.statusLabel).setTextColor(p.text)
        findViewById<android.widget.ImageView>(R.id.statusMode).imageTintList = csl(p.muted)
        findViewById<TextView>(R.id.appsTitle).setTextColor(p.muted)
        findViewById<TextView>(R.id.appsEdit).setTextColor(acc)
        paintSegment()
        renderApps()
    }

    private fun tintTree(v: View, p: Palette) {
        if (v.id == R.id.apps) return
        when (v) {
            is ViewGroup -> for (i in 0 until v.childCount) tintTree(v.getChildAt(i), p)
            is ImageButton -> v.imageTintList = csl(if ((v.parent as? View)?.id == R.id.dpad) p.arrow else p.text)
            is Button -> {}
            is TextView -> if (v.text == "VOL" || v.text == "CH") v.setTextColor(p.muted)
        }
    }

    /** Linha de baixo da pílula do topo: modo atual. */
    private fun paintSegment() {
        findViewById<TextView>(R.id.statusSub).apply {
            text = if (irMode) "Infravermelho · toque para trocar" else "Wi‑Fi · toque para trocar"
            setTextColor(pal.muted)
        }
    }

    /** Apps: uma tela só. Em cima os fixados no controle, embaixo os outros apps da TV. */
    private fun showApps() {
        val p = pal
        val cell = (resources.displayMetrics.widthPixels - dp(40)) / 4
        fun grid() = android.widget.GridLayout(this).apply { columnCount = 4 }
        fun label(t: String) = TextView(this).apply {
            text = t; textSize = 12f; setTextColor(p.muted); typeface = android.graphics.Typeface.DEFAULT_BOLD; letterSpacing = 0.06f
            setPadding(dp(2), dp(14), 0, dp(6))
        }
        val pinnedGrid = grid(); val otherGrid = grid()
        val otherLabel = label("OUTROS NA TV")
        val info = TextView(this).apply { textSize = 12f; setTextColor(p.muted) }
        val search = EditText(this).apply {
            hint = "Procurar app"; isSingleLine = true; textSize = 15f; setTextColor(p.text); setHintTextColor(p.muted)
            background = Themes.glass(p.btn, p.edge, dp(14).toFloat(), dp(1)); setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val refresh = Button(this).apply {
            text = "Atualizar"; isAllCaps = false; setTextColor(p.text); minHeight = dp(40); minimumHeight = dp(40)
            background = Themes.pressable(p, p.btn, dp(20).toFloat(), dp(1)); setPadding(dp(16), 0, dp(16), 0)
        }
        lateinit var dialog: AlertDialog
        fun add(g: android.widget.GridLayout, v: View) = g.addView(v, android.widget.GridLayout.LayoutParams().apply { width = cell; height = dp(86) })
        fun fill() {
            val q = norm(search.text.toString())
            val pinned = loadApps()
            pinnedGrid.removeAllViews(); otherGrid.removeAllViews()
            pinned.forEachIndexed { i, sc ->
                if (q.isNotEmpty() && !norm(sc.name).contains(q)) return@forEachIndexed
                add(pinnedGrid, appTile(sc.name, logoView(sc.name, sc.id), sc.power) { dialog.dismiss(); openShortcut(sc) }.apply {
                    setOnLongClickListener { buzz(Buzz.HEAVY); dialog.dismiss(); editApp(i); true }
                })
            }
            if (q.isEmpty()) add(pinnedGrid, appTile("Adicionar", glassIcon(R.drawable.ic_add), false) { dialog.dismiss(); addApp() })
            val others = tv.installed.filter { a -> pinned.none { norm(it.name) == norm(a.name) || it.id == a.id } }
                .filter { q.isEmpty() || norm(it.name).contains(q) }
            others.forEach { a ->
                add(otherGrid, appTile(a.name, logoView(a.name, a.id), false) { dialog.dismiss(); tv.launch(a.name, a.id) }.apply {
                    setOnLongClickListener {
                        buzz(Buzz.HEAVY)
                        val list = loadApps(); list.add(Shortcut(a.name, a.id)); saveApps(list)
                        status.text = "${a.name} fixado no controle"; fill(); true
                    }
                })
            }
            otherLabel.visibility = if (others.isEmpty() && tv.installed.isNotEmpty()) View.GONE else View.VISIBLE
            info.text = when {
                tv.installed.isEmpty() -> "Os apps da TV aparecem aqui com a TV ligada · toque em Atualizar"
                else -> "${tv.installed.size} na TV · via ${tv.appsSource} · segure para fixar ou editar"
            }
        }
        val again = Runnable { if (dialog.isShowing) fill() }
        fun refreshNow() {
            info.text = "Procurando apps na TV…"; tv.refreshApps()
            listOf(4000L, 9000L, 16000L).forEach { handler.postDelayed(again, it) }
        }
        refresh.setOnClickListener { buzz(); refreshNow() }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) = fill()
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val head = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply { text = "Apps"; textSize = 20f; setTextColor(p.text); typeface = android.graphics.Typeface.DEFAULT_BOLD })
                addView(info)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(refresh)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("FIXADOS NO CONTROLE")); addView(pinnedGrid); addView(otherLabel); addView(otherGrid)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(20))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(p.sheet); val r = dp(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            addView(View(context).apply { background = Themes.solid((p.muted and 0x00FFFFFF) or 0x66000000, dp(2).toFloat()) },
                LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = dp(12) })
            addView(head)
            addView(search, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
            addView(android.widget.ScrollView(context).apply { addView(content) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.58).toInt()))
        }
        dialog = AlertDialog.Builder(this).setView(box).create()
        dialog.setOnDismissListener { handler.removeCallbacks(again) }
        dialog.window?.apply {
            setGravity(android.view.Gravity.BOTTOM)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        fill()
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (tv.installed.isEmpty() && !irMode && tv.ip != null) refreshNow()
    }

    // ---------- Status (bolinha colorida) ----------

    private var autoScanned = false
    private var lastState: Tv.State? = null

    /** event = estado novo vindo da TV; null = só redesenhar com o último estado. */
    private fun refreshPill(event: Tv.State?) {
        if (event != null) lastState = event
        val st = lastState
        val (color, text) = when {
            irMode -> 0xFF64B5F6.toInt() to "Infravermelho · ${ir.brandLabel}"
            tv.connected -> 0xFF4CAF50.toInt() to tvLabel
            st == Tv.State.CONNECTING -> 0xFFFFB300.toInt() to "Conectando…"
            tv.ip == null -> 0xFFE53935.toInt() to "TV não encontrada"
            else -> 0xFFE53935.toInt() to "TV desligada"
        }
        findViewById<View>(R.id.statusDot).background.setTint(color)
        findViewById<TextView>(R.id.statusLabel).text = text
        if (event == Tv.State.CONNECTED) { autoScanned = false; ir.learnFrom(tv.brand); scheduleRenderApps() }
    }

    /** Aviso flutuante: aparece rápido (2 a 4 s), some sozinho e não repete a mesma frase em seguida. */
    private inner class Banner(private val view: TextView) {
        private val hide = Runnable { view.animate().alpha(0f).setDuration(200).withEndAction { view.visibility = View.GONE } }
        private var lastAt = 0L
        var text: CharSequence = ""
            set(v) {
                if (v.isEmpty()) return
                val now = System.currentTimeMillis()
                if (v.toString() == field.toString() && now - lastAt < 20_000) return   // mesma frase há pouco: não mostra de novo
                field = v; lastAt = now
                view.text = v
                if (view.visibility != View.VISIBLE) { view.alpha = 0f; view.visibility = View.VISIBLE }
                view.animate().alpha(1f).setDuration(150)
                handler.removeCallbacks(hide)
                handler.postDelayed(hide, (2000L + v.length * 25L).coerceAtMost(4000L))
            }
        init { view.setOnClickListener { handler.removeCallbacks(hide); hide.run() } }
    }

    /** Último toque do usuário (avisos de "TV desligada" só aparecem logo depois de um toque). */
    private var lastPressAt = 0L

    /**
     * Infravermelho: sai na hora. Wi‑Fi: se ainda não conectou e o celular tem IR, o botão sai pelo IR
     * (sem esperar a rede) e o Wi‑Fi conecta por trás; conectado, usa o Wi‑Fi.
     */
    private fun press(key: String) {
        lastPressAt = System.currentTimeMillis()
        when {
            irMode -> ir.send(key)
            !tv.connected && ir.supports(key) -> { ir.send(key); if (tv.ip != null) tv.connect() }
            else -> tv.key(key)
        }
    }

    /** Ligar/desligar: pelo IR é instantâneo (liga a TV sem depender da rede); sem IR, pela rede. */
    private fun powerKey() {
        lastPressAt = System.currentTimeMillis()
        when {
            irMode -> ir.send("KEY_POWER")
            !tv.connected && ir.supports("KEY_POWER") -> {
                ir.send("KEY_POWER")
                if (tv.ip != null) handler.postDelayed({ if (!irMode && !tv.connected) tv.connect() }, 8000)
            }
            else -> tv.power()
        }
    }

    private var resumed = false
    override fun onResume() {
        super.onResume(); resumed = true
        // Voltou da tela de permissão: continua a atualização
        pendingUpdate?.let { if (packageManager.canRequestPackageInstalls()) startUpdate(it) }
    }
    override fun onPause() { super.onPause(); resumed = false }
    override fun onStart() { super.onStart(); RemoteReceiver.hideNotification(this); if (!irMode) tv.connect() }
    override fun onStop() {
        super.onStop(); tv.disconnect()
        // Fora do app: volume e pausa ficam na notificação (e na tela de bloqueio)
        if (prefs.getBoolean("notif", true) && (Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED))
            RemoteReceiver.showNotification(this)
    }

    // ---------- Botões de volume do celular controlam a TV ----------

    private var lastVolKey = 0L
    private fun volKey(keyCode: Int) = if (!prefs.getBoolean("volKeys", true)) null else when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> "KEY_VOLUP"; KeyEvent.KEYCODE_VOLUME_DOWN -> "KEY_VOLDOWN"; else -> null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val key = volKey(keyCode) ?: return super.onKeyDown(keyCode, event)
        val now = SystemClock.uptimeMillis()
        if (event.repeatCount == 0 || now - lastVolKey >= 120) {
            lastVolKey = now; buzz(if (event.repeatCount == 0) Buzz.CLICK else Buzz.TICK); press(key)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (volKey(keyCode) != null) true else super.onKeyUp(keyCode, event)

    // ---------- Touchpad ----------

    private fun setupTouchPad() {
        val touch = findViewById<TouchPad>(R.id.touchpad)
        showTouchPad(prefs.getBoolean("touchpad", false))
        touch.onArrow = { k -> buzz(Buzz.TICK); press(k) }
        touch.onTap = {
            buzz()
            if (!touch.mouse) press("KEY_ENTER")
            else if (irMode) status.text = "O mouse só funciona no Wi-Fi" else tv.mouseClick()
        }
        touch.onMouse = { dx, dy -> if (!irMode) tv.mouseMove(dx, dy) }
        touch.onToggleMode = {
            buzz(Buzz.HEAVY)
            if (irMode && !touch.mouse) status.text = "O modo mouse só funciona no Wi-Fi: toque em Wi-Fi no topo"
            else if (!tv.hasMouse && !touch.mouse) status.text = "O modo mouse só funciona em TV Samsung e LG"
            else {
                touch.mouse = !touch.mouse
                status.text = if (touch.mouse) "Modo mouse: use no navegador da TV" else "Modo setas: deslize para navegar"
            }
        }
    }

    private fun showTouchPad(on: Boolean) {
        findViewById<View>(R.id.touchpad).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<View>(R.id.dpad).visibility = if (on) View.GONE else View.VISIBLE
        findViewById<android.widget.ImageButton>(R.id.padToggle).setImageResource(if (on) R.drawable.ic_dpad else R.drawable.ic_touch)
        prefs.edit().putBoolean("touchpad", on).apply()
    }

    /** Todo botão com android:tag="KEY_..." envia essa tecla. */
    private fun wire(v: View) {
        if (v is ViewGroup) for (i in 0 until v.childCount) wire(v.getChildAt(i))
        val key = v.tag as? String ?: return
        if (key in repeatKeys) holdToRepeat(v, key)
        else v.setOnClickListener { buzz(); press(key) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun holdToRepeat(v: View, key: String) {
        val repeat = object : Runnable {
            override fun run() { buzz(Buzz.TICK); press(key); handler.postDelayed(this, 120) }
        }
        v.setOnTouchListener { view, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true; buzz(); press(key)
                    handler.postDelayed(repeat, 450)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false; handler.removeCallbacks(repeat)
                }
            }
            true
        }
    }

    // ---------- Vibração ----------
    // Usa o motor de vibração direto (não depende da "vibração ao toque" do sistema).

    private enum class Buzz { CLICK, TICK, HEAVY }
    private val vibrator by lazy { getSystemService(Vibrator::class.java) }
    /** 0 = desligada, 1 = fraca, 2 = média, 3 = forte. */
    private var hapticLevel: Int
        get() = prefs.getInt("hapticLevel", if (prefs.getBoolean("haptic", true)) 2 else 0)
        set(v) { prefs.edit().putInt("hapticLevel", v).apply() }

    // Pulso com duração e força definidas: o "clique" padrão do Android é fraco demais em alguns celulares.
    private fun buzz(kind: Buzz = Buzz.CLICK, level: Int = hapticLevel) {
        val vib = vibrator ?: return
        if (level !in 1..3 || !vib.hasVibrator()) return
        val base = longArrayOf(0, 15, 25, 40)[level]
        val ms = when (kind) { Buzz.CLICK -> base; Buzz.TICK -> maxOf(8L, base / 2); Buzz.HEAVY -> base * 2 }
        val amp = if (vib.hasAmplitudeControl()) intArrayOf(0, 110, 190, 255)[level] else VibrationEffect.DEFAULT_AMPLITUDE
        vib.vibrate(VibrationEffect.createOneShot(ms, amp))
    }

    /** Configurações em tela cheia, no visual do tema: TV, Aparência, Controle e Sobre. Tudo muda na hora. */
    private fun showSettings() {
        val p = pal; val acc = accent; val d1 = dp(1)
        val dlg = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT; val match = LinearLayout.LayoutParams.MATCH_PARENT
        val bold = android.graphics.Typeface.DEFAULT_BOLD
        val reopen = { dlg.dismiss(); showSettings() }
        fun label(t: String) = TextView(this).apply {
            text = t; textSize = 12f; setTextColor(p.muted); typeface = bold; letterSpacing = 0.06f; setPadding(dp(4), dp(18), 0, dp(8))
        }
        fun card() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = Themes.glass(p.panel, p.edge, dp(20).toFloat(), d1) }
        fun divider(c: LinearLayout) = c.addView(View(this).apply { setBackgroundColor(p.edge) },
            LinearLayout.LayoutParams(match, d1).apply { marginStart = dp(16) })
        fun line(title: String, right: View?, click: (() -> Unit)? = null) = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL; minimumHeight = dp(54); setPadding(dp(16), dp(6), dp(14), dp(6))
            addView(TextView(context).apply { text = title; textSize = 15f; setTextColor(p.text) }, LinearLayout.LayoutParams(0, wrap, 1f))
            right?.let { addView(it) }
            if (click != null) setOnClickListener { buzz(); click() }
        }
        fun note(t: String, color: Int = p.muted) = TextView(this).apply { text = t; textSize = 13f; setTextColor(color) }
        fun toggle(key: String, def: Boolean = true, after: (Boolean) -> Unit = {}) = android.widget.Switch(this).apply {
            isChecked = prefs.getBoolean(key, def)
            thumbTintList = csl(Color.WHITE)
            trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(acc, (p.muted and 0x00FFFFFF) or 0x66000000))
            setOnCheckedChangeListener { _, on -> buzz(); prefs.edit().putBoolean(key, on).apply(); after(on) }
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(28)) }

        // Topo: voltar + título
        box.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.ic_chevron_down); rotation = 90f; imageTintList = csl(p.text)
                background = Themes.pressable(p, p.btn, -1f, d1); contentDescription = "Voltar"
                if (p.raised) elevation = dp(3).toFloat()
                setOnClickListener { buzz(); dlg.dismiss() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(TextView(context).apply { text = "Configurações"; textSize = 22f; typeface = bold; setTextColor(p.text); setPadding(dp(14), 0, 0, 0) })
        })

        // TV conectada
        val tvSub = when {
            irMode -> "Modo infravermelho"
            tv.connected -> "${tv.brandName} · conectada pelo Wi‑Fi"
            tv.ip != null -> "${tv.brandName} · desconectada"
            else -> "Nenhuma TV encontrada ainda"
        } + (tv.voiceSupport?.let { if (it) " · voz" else "" } ?: "")
        box.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(12), dp(12))
            background = Themes.glass(p.panel, p.edge, dp(20).toFloat(), d1)
            addView(android.widget.ImageView(context).apply {
                setImageResource(R.drawable.ic_input); imageTintList = csl(acc); scaleType = android.widget.ImageView.ScaleType.CENTER
                background = Themes.solid((acc and 0x00FFFFFF) or 0x24000000, dp(14).toFloat())
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(8), 0)
                addView(TextView(context).apply { text = tvLabel; textSize = 15f; typeface = bold; setTextColor(p.text) })
                addView(note(tvSub))
            }, LinearLayout.LayoutParams(0, wrap, 1f))
            addView(TextView(context).apply {
                text = "Trocar"; textSize = 13f; typeface = bold; setTextColor(acc); gravity = android.view.Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0); minHeight = dp(38)
                background = Themes.solid((acc and 0x00FFFFFF) or 0x24000000, dp(19).toFloat())
                setOnClickListener { buzz(); dlg.dismiss(); scan() }
            })
        }, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(16) })

        // Aparência: os 4 temas lado a lado + destaque + seguir o celular
        box.addView(label("APARÊNCIA"))
        val auto = prefs.getBoolean("themeAuto", false)
        box.addView(LinearLayout(this).apply {
            Themes.all.forEachIndexed { i, t ->
                val on = !auto && t.name == p.name
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
                    setPadding(dp(6), dp(6), dp(6), dp(8))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat(); setColor((p.panel[0]))
                        setStroke(if (on) dp(2) else d1, if (on) acc else p.edge)
                    }
                    contentDescription = "Tema ${t.name}"
                    addView(android.widget.FrameLayout(context).apply {
                        background = CrystalBackground(t); clipToOutline = true
                        outlineProvider = object : android.view.ViewOutlineProvider() {
                            override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(11).toFloat()) }
                        }
                        addView(View(context).apply { background = Themes.glass(t.btn, t.edge, -1f, d1) },
                            android.widget.FrameLayout.LayoutParams(dp(28), dp(28), android.view.Gravity.CENTER))
                    }, LinearLayout.LayoutParams(match, dp(62)))
                    addView(TextView(context).apply {
                        text = t.name; textSize = 11f; typeface = bold; setTextColor(p.text); gravity = android.view.Gravity.CENTER; setPadding(0, dp(6), 0, 0)
                    })
                    setOnClickListener {
                        buzz(); prefs.edit().putString("theme", t.name).putBoolean("themeAuto", false).apply(); applyTheme(); reopen()
                    }
                }, LinearLayout.LayoutParams(0, wrap, 1f).apply { if (i > 0) marginStart = dp(8) })
            }
        })
        val appearance = card()
        appearance.addView(line("Destaque", LinearLayout(this).apply {
            val idx = prefs.getInt("accent", 0).coerceIn(0, 3)
            p.accents.forEachIndexed { i, c ->
                addView(View(context).apply {
                    contentDescription = "Destaque ${Themes.accentNames[i]}"
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(c)
                        setStroke(if (i == idx) dp(3) else d1, if (i == idx) p.text else p.edge)
                    }
                    setOnClickListener { buzz(); prefs.edit().putInt("accent", i).apply(); applyTheme(); reopen() }
                }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginStart = dp(10) })
            }
        }))
        divider(appearance)
        appearance.addView(line("Seguir o tema do celular", toggle("themeAuto", false) { applyTheme(); reopen() }))
        box.addView(appearance, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10) })

        // Controle: vibração, volume do celular e notificação
        box.addView(label("CONTROLE"))
        val control = card()
        val levels = listOf("Off", "Fraca", "Média", "Forte")
        val seg = LinearLayout(this).apply { setPadding(dp(3), dp(3), dp(3), dp(3)); background = Themes.solid((p.muted and 0x00FFFFFF) or 0x1F000000, dp(14).toFloat()) }
        fun paintSeg() = levels.indices.forEach { i ->
            (seg.getChildAt(i) as TextView).apply {
                val on = i == hapticLevel
                setTextColor(if (on) acc else p.muted)
                background = if (on) Themes.solid(if (p.dark) 0x33FFFFFF else Color.WHITE, dp(11).toFloat()) else null
            }
        }
        levels.forEachIndexed { i, t ->
            seg.addView(TextView(this).apply {
                text = t; textSize = 12f; typeface = bold; setPadding(dp(9), dp(6), dp(9), dp(6))
                setOnClickListener { hapticLevel = i; buzz(level = i); paintSeg() }
            })
        }
        paintSeg()
        control.addView(line("Vibração", seg)); divider(control)
        control.addView(line("Volume do celular controla a TV", toggle("volKeys"))); divider(control)
        control.addView(line("Controle na notificação", toggle("notif") { on ->
            if (on && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 9)
        }))
        box.addView(control)

        // Apps da TV e versão
        val about = card()
        about.addView(line("Diagnóstico da conexão", note("Enviar relatório  ›", acc).apply { typeface = bold }) { showDiag() })
        divider(about)
        about.addView(line("Versão $myVersion", note("Verificar atualização", acc).apply { typeface = bold }) { dlg.dismiss(); checkUpdate() })
        tv.lastError?.let { divider(about); about.addView(line("Último erro da TV", note(it.take(40)))) }
        if (IrCodes.brands.isNotEmpty()) about.addView(note("Contains/accesses irdb by Simon Peter and contributors, used under permission. " +
            "For licensing details and for information on how to contribute to the database, see https://github.com/probonopd/irdb").apply {
            textSize = 10f; setPadding(dp(16), dp(4), dp(16), dp(12))
        })
        box.addView(about, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(14) })

        dlg.setContentView(android.widget.ScrollView(this).apply { addView(box) })
        dlg.window?.apply {
            setBackgroundDrawable(CrystalBackground(p))
            statusBarColor = p.base; navigationBarColor = p.base
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = if (p.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        dlg.show()
    }

    /** Relatório da conexão: o que aconteceu, passo a passo, para mandar pelo WhatsApp. */
    private fun report(): String = buildString {
        appendLine("Relatório · Controle TV $myVersion")
        appendLine("Celular: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
        appendLine("TV: ${tv.brandName} · ${tv.tvName ?: "-"} · modelo ${tv.model ?: "-"} · IP ${tv.ip ?: "-"}")
        appendLine("Modo: ${if (irMode) "infravermelho" else "Wi‑Fi"} · conectado: ${if (tv.connected) "sim" else "não"} · apps: ${tv.installed.size} (${tv.appsSource})")
        tv.lastError?.let { appendLine("Último erro: $it") }
        appendLine("--- passo a passo ---")
        append(Diag.text().ifEmpty { "(vazio: toque num botão do controle para tentar conectar e abra de novo)" })
    }

    private fun showDiag() {
        val text = report()
        val view = TextView(this).apply {
            this.text = text; textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        AlertDialog.Builder(this).setTitle("Diagnóstico")
            .setView(android.widget.ScrollView(this).apply { addView(view) })
            .setPositiveButton("Enviar relatório") { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
                }, "Enviar relatório"))
            }
            .setNeutralButton("Tentar conectar") { _, _ -> if (!irMode) { autoScanned = false; tv.connect() } }
            .setNegativeButton("Fechar", null).show()
    }

    /** IP da TV digitado à mão, ou procurar no Wi-Fi. */
    private fun askIp() {
        val input = EditText(this).apply { hint = "Ex.: 192.168.0.15"; inputType = InputType.TYPE_CLASS_PHONE; setText(tv.ip ?: "") }
        AlertDialog.Builder(this).setTitle("IP da TV")
            .setMessage("Na TV, procure em Configurações › Rede › Status/Informações da rede")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("Conectar") { _, _ ->
                val ip = input.text.toString().trim().ifEmpty { return@setPositiveButton }
                status.text = "Verificando a TV em $ip…"
                thread {
                    val f = TvFinder.identify(ip)
                    runOnUiThread { if (f != null) useTv(f) else status.text = "Nenhuma TV respondeu em $ip" }
                }
            }
            .setNeutralButton("Procurar no Wi‑Fi") { _, _ -> scan() }
            .setNegativeButton("Cancelar", null).show()
    }

    /** Conexão: escolher IR ou Wi-Fi, reconectar ou procurar a TV. */
    private fun showConnection() {
        val modes = if (ir.available) arrayOf("Wi‑Fi · $tvLabel", "Infravermelho · ${ir.brandLabel}")
            else arrayOf("Wi‑Fi · $tvLabel")
        val sel = if (irMode) 1 else 0
        AlertDialog.Builder(this).setTitle("Conexão")
            .setSingleChoiceItems(modes, sel) { d, w ->
                buzz()
                val useIr = w == 1
                if (useIr != irMode) { irMode = useIr; applyMode() } else refreshPill(null)
                d.dismiss()
            }
            .setPositiveButton(if (irMode) "OK" else "Reconectar") { _, _ ->
                if (irMode) status.text = "Modo IR: aponte o topo do celular para a TV"
                else if (tv.ip == null) scan() else { autoScanned = false; tv.connect() }
            }
            .setNeutralButton("Procurar outra TV") { _, _ -> scan(pick = true) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    /** Painel "Mais" vindo de baixo: Fonte, Menu, Enter, teclado, touchpad, apps e números. */
    private fun showMore() {
        val sheet = layoutInflater.inflate(R.layout.more, null)
        wire(sheet)
        val dialog = AlertDialog.Builder(this).setView(sheet).create()
        val p = pal
        sheet.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(p.sheet); val r = dp(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        sheet.findViewById<View>(R.id.moreGrab).background = Themes.solid((p.muted and 0x00FFFFFF) or 0x66000000, dp(2).toFloat())
        sheet.findViewById<TextView>(R.id.moreTitle).setTextColor(p.text)
        fun paint(v: View) {
            if (v is ViewGroup) for (i in 0 until v.childCount) paint(v.getChildAt(i))
            else if (v is Button) {
                v.setTextColor(p.text); v.background = Themes.pressable(p, p.btn, dp(18).toFloat(), dp(1))
                if (p.raised) v.elevation = dp(2).toFloat()
            }
        }
        paint(sheet)
        dialog.window?.apply {
            setGravity(android.view.Gravity.BOTTOM)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** O direcional diminui se a tela for baixa, para tudo caber sem rolar. */
    private fun fitDpad() {
        val pads = listOf(findViewById<View>(R.id.dpad), findViewById<View>(R.id.touchpad))
        findViewById<View>(R.id.dpadBox).addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val s = ((bottom - top - dp(8)) / dp(264).toFloat()).coerceIn(0.5f, 1f)
            pads.forEach { it.scaleX = s; it.scaleY = s }
        }
    }

    /** Procura TVs de todas as marcas no Wi‑Fi. Uma só: conecta direto; várias: deixa escolher. */
    private fun scan(pick: Boolean = false) {
        status.text = "Procurando TVs no Wi‑Fi…"
        thread {
            val list = TvFinder.find(this)
            runOnUiThread {
                when {
                    !pick && list.size == 1 && tv.ip == null -> useTv(list[0])
                    !pick && list.size == 1 && list[0].ip == tv.ip && list[0].brand == tv.brand -> { status.text = "TV encontrada"; tv.connect() }
                    else -> showTvPicker(list)
                }
            }
        }
    }

    // ---------- Teclado e voz ----------

    private var tvKeyboardOpen = false
    private var keyboardDialog: AlertDialog? = null

    /** Só o Wi-Fi manda texto; pelo infravermelho não existe esse comando. */
    private fun canType(): Boolean {
        if (irMode) { status.text = "Para escrever, toque em Wi-Fi no topo"; return false }
        if (tv.ip == null) { status.text = "Toque em ⚙ para achar a TV no Wi-Fi primeiro"; return false }
        return true
    }

    private fun sendText(t: String) {
        if (t.isBlank() || !canType()) return
        tv.text(t); tv.textEnd()
        status.text = if (tvKeyboardOpen) "Enviado: $t" else "Enviado: $t (se nada aparecer, selecione o campo de texto na TV)"
    }

    /** Caixa de texto com o teclado do celular (Gboard tem o microfone para ditar). */
    private fun showKeyboard() {
        if (keyboardDialog?.isShowing == true || !canType()) return
        val input = EditText(this).apply {
            hint = "Digite ou toque no microfone do teclado"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val box = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)) }
        val dialog = AlertDialog.Builder(this).setTitle("Escrever na TV").setView(box)
            .setPositiveButton("Enviar") { _, _ -> sendText(input.text.toString()) }
            .setNeutralButton("Ditar") { _, _ -> listen(SPEECH_TEXT) }
            .setNegativeButton("Fechar", null)
            .create()
        input.setOnEditorActionListener { _, action, e ->
            if (action == EditorInfo.IME_ACTION_SEARCH || e?.keyCode == KeyEvent.KEYCODE_ENTER) {
                buzz(); sendText(input.text.toString()); dialog.dismiss(); true
            } else false
        }
        dialog.setOnDismissListener { keyboardDialog = null }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        keyboardDialog = dialog
        dialog.show()
        input.requestFocus()
    }

    /** Toque: comando de voz do app. Segurar: tecla de voz da TV (experimental, só se a TV tiver microfone). */
    @SuppressLint("ClickableViewAccessibility")
    private fun voiceButton(v: View) {
        var holding = false
        val startHold = Runnable {
            if (irMode || tv.ip == null) return@Runnable
            holding = true; buzz(Buzz.HEAVY)
            tv.key("KEY_BT_VOICE", "Press")
            status.text = if (tv.voiceSupport == false) "Sua TV diz que não tem voz. Tentando mesmo assim… fale perto da TV"
                else "Assistente da TV: fale agora e solte o botão"
        }
        v.setOnTouchListener { view, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { view.isPressed = true; holding = false; handler.postDelayed(startHold, 600) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false; handler.removeCallbacks(startHold)
                    if (holding) tv.key("KEY_BT_VOICE", "Release")
                    else if (e.action == MotionEvent.ACTION_UP) { buzz(); listen(SPEECH_COMMAND) }
                }
            }
            true
        }
    }

    private fun listen(mode: Int) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, if (mode == SPEECH_TEXT) "Fale o que escrever na TV"
                else "Ex.: abrir Netflix, aumentar volume, canal 12, pesquisar…")
        try { startActivityForResult(intent, mode) }
        catch (_: ActivityNotFoundException) { status.text = "Este celular não tem reconhecimento de voz do Google" }
    }

    @Deprecated("API de Activity simples")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
        if (resultCode != RESULT_OK) return
        if (requestCode == SPEECH_TEXT) sendText(said) else command(said)
    }

    private fun plain(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").trim()

    /** Aperta a tecla n vezes, com um intervalo curto entre elas. */
    private fun pressTimes(key: String, n: Int) = repeat(n.coerceIn(1, 30)) { i -> handler.postDelayed({ press(key) }, i * 180L) }

    /** "Alexa" do app: entende frases simples e aperta os botões. */
    private fun command(said: String) {
        val t = plain(said)
        val n = Regex("\\d+").find(t)?.value?.toIntOrNull()
        fun has(vararg w: String) = w.any { t.contains(it) }
        val rest = { prefix: Regex -> said.replace(prefix, "").trim() }
        val done = "Voz: \"$said\""
        when {
            t.matches(Regex("^(pesquisar|pesquisa|procurar|procura|buscar|busca|digitar|digita|escrever|escreve)\\b.*")) -> {
                sendText(rest(Regex("^\\S+\\s*(por\\s+)?", RegexOption.IGNORE_CASE))); return
            }
            t.matches(Regex("^(abrir|abre|abra|iniciar|inicia|entrar no|entrar na|ir para o|ir para a)\\b.*")) -> {
                val app = rest(Regex("^(abrir|abre|abra|iniciar|inicia|entrar n[oa]|ir para [oa])\\s*(o |a )?", RegexOption.IGNORE_CASE))
                val saved = loadApps().firstOrNull { plain(it.name).filter(Char::isLetterOrDigit) == plain(app).filter(Char::isLetterOrDigit) }
                if (irMode) { status.text = "Para abrir apps, troque para Wi-Fi"; return }
                if (saved != null) openShortcut(saved) else tv.launch(app, ""); return
            }
            has("desliga", "ligar", "liga a tv") -> { buzz(Buzz.HEAVY); powerKey() }
            has("tirar o mudo", "tira o mudo", "mudo", "silencia", "som de volta") -> press("KEY_MUTE")
            has("aumenta", "mais alto", "sobe o volume", "subir o volume", "volume mais") -> pressTimes("KEY_VOLUP", n ?: 3)
            has("diminui", "abaixa", "baixa o volume", "mais baixo", "volume menos") -> pressTimes("KEY_VOLDOWN", n ?: 3)
            has("proximo canal", "canal acima", "sobe canal", "subir canal") -> press("KEY_CHUP")
            has("canal anterior", "canal abaixo", "desce canal", "descer canal") -> press("KEY_CHDOWN")
            t.startsWith("canal") && n != null -> n.toString().forEachIndexed { i, c -> handler.postDelayed({ press("KEY_$c") }, i * 250L) }
            has("voltar", "volta") -> press("KEY_RETURN")
            has("inicio", "home", "tela inicial") -> press("KEY_HOME")
            has("menu", "configurac") -> press("KEY_MENU")
            has("fonte", "entrada", "hdmi") -> press("KEY_SOURCE")
            has("cima", "sobe") -> pressTimes("KEY_UP", n ?: 1)
            has("baixo", "desce") -> pressTimes("KEY_DOWN", n ?: 1)
            has("esquerda") -> pressTimes("KEY_LEFT", n ?: 1)
            has("direita") -> pressTimes("KEY_RIGHT", n ?: 1)
            t == "ok" || has("confirma", "enter", "seleciona") -> press("KEY_ENTER")
            tvKeyboardOpen -> { sendText(said); return }
            else -> { status.text = "Não entendi: \"$said\". Tente \"abrir Netflix\", \"aumentar volume\", \"pesquisar …\""; return }
        }
        status.text = done
    }

    // ---------- Atalhos de apps ----------

    private val defaultApps = """[
        {"name":"Netflix","id":"3201907018807"},
        {"name":"Prime Video","id":"3201910019365"},
        {"name":"Disney+","id":"3201901017640"},
        {"name":"Crunchyroll","id":""},
        {"name":"YouTube","id":"111299001912"},
        {"name":"Samsung TV Plus","id":""},
        {"name":"Browser","id":"org.tizen.browser"}]"""

    /** Atalho de app. power = "cena": liga a TV antes de abrir o app. */
    private data class Shortcut(val name: String, val id: String, val power: Boolean = false)

    private fun loadApps(): MutableList<Shortcut> {
        val arr = JSONArray(prefs.getString("apps", null) ?: defaultApps)
        return (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Shortcut(o.getString("name"), o.optString("id"), o.optBoolean("power")) } }
            .toMutableList()
    }

    private fun saveApps(list: List<Shortcut>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("id", it.id).put("power", it.power)) }
        prefs.edit().putString("apps", arr.toString()).apply()
        renderApps()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------- Atalhos com logo ----------

    /** Cor da marca e inicial, usadas enquanto a logo verdadeira (vinda da TV) não chegou. */
    private val brands = listOf(
        "netflix" to (0xFFE50914 to "N"), "primevideo" to (0xFF00A8E1 to "prime"), "prime" to (0xFF00A8E1 to "prime"),
        "disney" to (0xFF0E2A8C to "D+"), "crunchyroll" to (0xFFF47521 to "C"), "xbox" to (0xFF107C10 to "X"),
        "youtube" to (0xFFFF0000 to "▶"), "globoplay" to (0xFFFF1E4F to "g"), "max" to (0xFF002BE7 to "max"),
        "hbo" to (0xFF5822B4 to "HBO"), "spotify" to (0xFF1DB954 to "S"), "twitch" to (0xFF9146FF to "T"),
        "paramount" to (0xFF0064FF to "P+"), "appletv" to (0xFF1C1C1E to "tv"), "pluto" to (0xFF2D2D2D to "P"),
        "deezer" to (0xFFA238FF to "D"), "starplus" to (0xFF0E2A8C to "D+"),
        "tvplus" to (0xFF1428A0 to "TV+"), "browser" to (0xFF3949AB to "www"), "internet" to (0xFF3949AB to "www")
    )
    private val palette = intArrayOf(0xFF5C6BC0.toInt(), 0xFF26A69A.toInt(), 0xFFAB47BC.toInt(), 0xFFEF6C00.toInt(), 0xFF8D6E63.toInt())

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** Logo guardada do app (a TV manda quando conecta pelo Wi-Fi). */
    private fun iconFor(name: String, id: String): android.graphics.Bitmap? {
        val key = "icon_" + norm(name)
        val appId = tv.findApp(name)?.id?.also { prefs.edit().putString(key, it).apply() }
            ?: prefs.getString(key, null) ?: id.ifEmpty { return null }
        val f = tv.iconFile(appId)
        return if (f.exists()) android.graphics.BitmapFactory.decodeFile(f.path) else null
    }

    private fun rounded(color: Int) = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(color) }

    private fun logoView(name: String, id: String): View {
        iconFor(name, id)?.let { bmp ->
            return android.widget.ImageView(this).apply {
                setImageBitmap(bmp); scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = rounded(0xFF000000.toInt()); clipToOutline = true
            }
        }
        val n = norm(name)
        val (color, mono) = brands.firstOrNull { n.contains(it.first) }?.second?.let { it.first.toInt() to it.second }
            ?: (palette[Math.floorMod(n.hashCode(), palette.size)] to name.take(1).uppercase())
        return monogram(mono, color)
    }

    private fun monogram(text: String, color: Int) = TextView(this).apply {
        this.text = text; gravity = android.view.Gravity.CENTER; setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        textSize = when { text.length >= 4 -> 12f; text.length == 3 -> 14f; else -> 21f }
        background = rounded(color)
    }

    private val renderAppsRunnable = Runnable { renderApps() }
    /** Junta vários ícones que chegam juntos numa só atualização da tela. */
    private fun scheduleRenderApps() { handler.removeCallbacks(renderAppsRunnable); handler.postDelayed(renderAppsRunnable, 300) }

    /** Uma linha de logos: até 7 apps + "Adicionar" (ou "Todos os apps" se tiver mais de 7). */
    private fun renderApps() {
        appsRow.removeAllViews()
        val apps = loadApps()
        val slots = 5
        val shown = if (apps.size < slots) apps.size else slots - 1
        apps.take(shown).forEachIndexed { i, sc ->
            appsRow.addView(appTile(sc.name, logoView(sc.name, sc.id), sc.power) { openShortcut(sc) }.also { enableDrag(it, i) })
        }
        appsRow.addView(if (apps.size >= slots) appTile("Todos", glassIcon(R.drawable.ic_grid), false) { showApps() }
            else appTile("Adicionar", glassIcon(R.drawable.ic_add), false) { addApp() })
        repeat(slots - appsRow.childCount) { appsRow.addView(View(this), LinearLayout.LayoutParams(0, dp(78), 1f)) }
    }

    /** Logo do app com o nome embaixo; cena = bolinha vermelha no canto. */
    private fun appTile(name: String, logo: View, scene: Boolean, click: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
        contentDescription = if (scene) "$name (liga a TV e abre)" else name
        stateListAnimator = AnimatorInflater.loadStateListAnimator(context, R.animator.press)
        val box = android.widget.FrameLayout(context)
        if (pal.raised) logo.elevation = dp(3).toFloat()
        box.addView(logo, android.widget.FrameLayout.LayoutParams(dp(52), dp(52), android.view.Gravity.CENTER))
        if (scene) box.addView(View(context).apply { background = getDrawable(R.drawable.dot); background.setTint(0xFFE53935.toInt()); elevation = dp(4).toFloat() },
            android.widget.FrameLayout.LayoutParams(dp(10), dp(10), android.view.Gravity.TOP or android.view.Gravity.END))
        addView(box, LinearLayout.LayoutParams(dp(56), dp(56)))
        addView(TextView(context).apply {
            text = name; textSize = 11f; setTextColor(pal.muted); singleLine(); gravity = android.view.Gravity.CENTER
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        layoutParams = LinearLayout.LayoutParams(0, dp(78), 1f)
        setOnClickListener { buzz(); click() }
    }

    private fun TextView.singleLine() { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END }

    /** Quadrado de vidro com um ícone (Todos / Adicionar). */
    private fun glassIcon(icon: Int) = android.widget.ImageView(this).apply {
        setImageResource(icon); scaleType = android.widget.ImageView.ScaleType.CENTER
        imageTintList = android.content.res.ColorStateList.valueOf(pal.muted)
        background = Themes.glass(pal.btn, pal.edge, dp(16).toFloat(), dp(1))
    }

    /** Abre o app; se for "cena" e a TV estiver desligada, liga antes (Wake-on-LAN). */
    private fun openShortcut(sc: Shortcut) {
        if (sc.power && !tv.connected) {
            status.text = "Ligando a TV e abrindo ${sc.name}…"
            tv.power()
        }
        tv.launch(sc.name, sc.id)
    }

    /** Segurar e arrastar troca o atalho de lugar; segurar e soltar no mesmo lugar abre o menu. */
    private fun enableDrag(v: View, index: Int) {
        v.setOnLongClickListener {
            buzz(Buzz.HEAVY)
            v.startDragAndDrop(android.content.ClipData.newPlainText("atalho", index.toString()), View.DragShadowBuilder(v), index, 0)
            true
        }
        v.setOnDragListener { view, e ->
            when (e.action) {
                DragEvent.ACTION_DRAG_ENTERED -> view.alpha = 0.5f
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> view.alpha = 1f
                DragEvent.ACTION_DROP -> {
                    view.alpha = 1f
                    val from = e.localState as? Int ?: return@setOnDragListener false
                    if (from == index) editApp(index)
                    else { buzz(); saveApps(loadApps().apply { add(index, removeAt(from)) }) }
                }
            }
            true
        }
    }

    /** Lista com a logo de cada app (usada para escolher apps da TV e na lista "Mais"). */
    private fun appAdapter(items: List<Pair<String, String>>) = object : android.widget.BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convertView: View?, parent: ViewGroup) = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(10))
            addView(logoView(items[p].first, items[p].second), LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(TextView(context).apply { text = items[p].first; textSize = 16f; setPadding(dp(16), 0, 0, 0) })
        }
    }

    private fun editApp(i: Int) {
        val list = loadApps()
        val sc = list[i]
        status.text = "Dica: segure e arraste um atalho para trocar de lugar"
        AlertDialog.Builder(this).setTitle(sc.name)
            .setItems(arrayOf("Escolher o app da TV",
                if (sc.power) "Não ligar a TV junto" else "Ligar a TV e abrir (cena)", "Remover atalho")) { _, which ->
                when (which) {
                    0 -> pickFromTv { name, id -> list[i] = sc.copy(id = id); saveApps(list); toast("$name vinculado") }
                    1 -> {
                        list[i] = sc.copy(power = !sc.power); saveApps(list)
                        status.text = if (!sc.power) "${sc.name}: agora liga a TV e abre o app" else "${sc.name}: só abre o app"
                    }
                    else -> { list.removeAt(i); saveApps(list) }
                }
            }.show()
    }

    /** O código do app não existe nesta TV (404): oferece escolher o certo na lista da TV. */
    private fun relink(name: String) {
        val list = loadApps()
        val i = list.indexOfFirst { it.name == name }
        if (i < 0 || isFinishing) return
        AlertDialog.Builder(this).setTitle("$name não abriu")
            .setMessage("A TV disse que esse app não está instalado com esse código. Quer escolher o app certo na lista da TV?")
            .setPositiveButton("Escolher") { _, _ ->
                pickFromTv { n, id -> list[i] = list[i].copy(id = id); saveApps(list); status.text = "$name agora abre \"$n\"" }
            }
            .setNegativeButton("Remover atalho") { _, _ -> list.removeAt(i); saveApps(list) }
            .setNeutralButton("Fechar", null).show()
    }

    private fun addApp() = pickFromTv { name, id -> saveApps(loadApps().apply { add(Shortcut(name, id)) }) }

    /** Mostra os apps instalados na TV; se a lista não vier, pede nome e ID manualmente. */
    private fun pickFromTv(done: (String, String) -> Unit) {
        val apps = tv.installed
        if (apps.isEmpty()) {
            if (tv.ip != null && !tv.connected) {
                tv.connect(); status.text = "Buscando apps da TV… tente de novo em alguns segundos"
            }
            manualApp(done); return
        }
        AlertDialog.Builder(this).setTitle("Apps da TV")
            .setAdapter(appAdapter(apps.map { it.name to it.id })) { _, w -> done(apps[w].name, apps[w].id) }
            .setNeutralButton("Digitar ID") { _, _ -> manualApp(done) }
            .show()
    }

    private fun manualApp(done: (String, String) -> Unit) {
        val name = EditText(this).apply { hint = "Nome (ex.: YouTube)" }
        val id = EditText(this).apply { hint = "ID do app na TV (opcional)" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(name); addView(id)
        }
        AlertDialog.Builder(this).setTitle("Novo atalho")
            .setMessage("Sem ID, o app procura pelo nome na TV (precisa do Wi-Fi).")
            .setView(box)
            .setPositiveButton("Adicionar") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) done(n, id.text.toString().trim())
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun toast(t: String) { status.text = t }

    // ---------- Atualização ----------
    // Baixa o APK do GitHub e abre a tela "Instalar" do Android direto (sem navegador).

    private val myVersion: Long get() = packageManager.getPackageInfo(packageName, 0).longVersionCode
    private var pendingUpdate: Long? = null

    private fun info(title: String, msg: String) =
        AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show()

    /** silent = verificação automática ao abrir: só aparece se houver versão nova. */
    private fun checkUpdate(silent: Boolean = false) {
        if (!silent) status.text = "Verificando atualização…"
        thread {
            var why = ""
            val latest = runCatching {
                val c = URL(RELEASES_API).openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                when (val code = c.responseCode) {
                    200 -> Unit
                    404 -> error("o repositório está privado ou sem versões publicadas (404)")
                    403, 429 -> error("o GitHub limitou os acessos por agora ($code). Tente daqui a pouco")
                    else -> error("o GitHub respondeu $code")
                }
                JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    .getString("tag_name").removePrefix("v").toLong()
            }.onFailure { why = it.message ?: it.javaClass.simpleName }.getOrNull()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                prefs.edit().putLong("lastUpdateCheck", System.currentTimeMillis()).apply()
                when {
                    latest == null -> if (!silent) info("Atualização", "Não consegui verificar.\n\nMotivo: $why")
                    latest <= myVersion -> if (!silent) info("Atualização", "Você já tem a versão mais nova ($myVersion).")
                    else -> AlertDialog.Builder(this)
                        .setTitle("Versão $latest disponível")
                        .setMessage("Você tem a versão $myVersion. Atualizar agora?")
                        .setPositiveButton("Atualizar") { _, _ -> startUpdate(latest) }
                        .setNegativeButton("Agora não", null).show()
                }
                if (!silent) status.text = if (irMode) "Infravermelho: aponte o celular para a TV" else if (tv.connected) "Conectado à TV" else ""
            }
        }
    }

    private fun startUpdate(ver: Long) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingUpdate = ver
            AlertDialog.Builder(this).setTitle("Permitir atualizações")
                .setMessage("Na próxima tela, ative \"Permitir desta fonte\" para o Controle TV e volte. Só precisa fazer isso uma vez.")
                .setPositiveButton("Abrir") { _, _ ->
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Cancelar") { _, _ -> pendingUpdate = null }.show()
            return
        }
        pendingUpdate = null
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(this).apply { text = "Baixando…"; setPadding(0, 0, 0, dp(8)) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(8)); addView(label); addView(bar)
        }
        val progress = AlertDialog.Builder(this).setTitle("Atualizando para a versão $ver").setView(box).setCancelable(false).show()
        thread {
            val error = runCatching {
                val c = URL("$RELEASES/download/v$ver/controle-tv.apk")
                    .openConnection() as HttpURLConnection
                c.connectTimeout = 10000; c.readTimeout = 20000
                val total = c.contentLengthLong
                val installer = packageManager.packageInstaller
                val params = android.content.pm.PackageInstaller.SessionParams(
                    android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    c.inputStream.use { input ->
                        session.openWrite("controle-tv.apk", 0, if (total > 0) total else -1).use { out ->
                            val buf = ByteArray(64 * 1024); var done = 0L; var last = -1
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n
                                val pct = if (total > 0) (done * 100 / total).toInt() else 0
                                if (pct != last) { last = pct; runOnUiThread { bar.progress = pct; label.text = "Baixando… $pct%" } }
                            }
                            session.fsync(out)
                        }
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pi = PendingIntent.getActivity(this, 7,
                        Intent(this, MainActivity::class.java).setAction(ACTION_INSTALLED), flags)
                    session.commit(pi.intentSender)
                }
            }.exceptionOrNull()
            runOnUiThread {
                progress.dismiss()
                if (error != null) updateFailed(ver, error.message ?: "erro ao baixar")
            }
        }
    }

    /** Resposta do instalador do Android (chega aqui pelo launchMode singleTop). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != ACTION_INSTALLED) return
        when (intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let { startActivity(it) }
            }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> Unit
            android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED -> status.text = "Atualização cancelada"
            else -> updateFailed(null, intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "o Android recusou a instalação")
        }
    }

    /** Se o instalador interno falhar (alguns celulares bloqueiam), oferece o navegador. */
    private fun updateFailed(ver: Long?, why: String) {
        val url = if (ver != null) "$RELEASES/download/v$ver/controle-tv.apk"
            else "$RELEASES/latest/download/controle-tv.apk"
        AlertDialog.Builder(this).setTitle("Não deu para atualizar")
            .setMessage("Motivo: $why\n\nQuer baixar pelo navegador?")
            .setPositiveButton("Abrir navegador") { _, _ -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .setNegativeButton("Fechar", null).show()
    }
}
