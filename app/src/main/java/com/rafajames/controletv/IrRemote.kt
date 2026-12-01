package com.rafajames.controletv

import android.content.Context
import android.hardware.ConsumerIrManager
import java.util.concurrent.Executors

/**
 * Controle infravermelho universal. Marca desconhecida ("auto"): cada botão sai nos códigos de todas
 * as marcas em sequência (a TV só obedece ao dela). Marca conhecida: só os códigos dela.
 */
class IrRemote(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val ir = ctx.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
    private val worker = Executors.newSingleThreadExecutor()
    val available: Boolean get() = ir?.hasIrEmitter() == true

    /** "auto" ou o id da marca ("samsung", "lg", "sony"…). */
    var brand: String
        get() = prefs.getString("irBrand2", "auto") ?: "auto"
        set(v) { prefs.edit().putString("irBrand2", v).apply() }

    /** Nome para mostrar: "universal" ou a marca. */
    val brandLabel: String get() = when (brand) { "auto" -> "universal"; "samsung" -> "Samsung"; "lg" -> "LG"; else -> others[brand]?.name ?: brand }

    /** A TV conectou pelo Wi‑Fi: se tivermos códigos dessa marca, o infravermelho passa a usar só eles. */
    fun learnFrom(tvBrand: String) { if (tvBrand == "samsung" || tvBrand == "lg" || tvBrand in others) brand = tvBrand }

    private val others = IrCodes.brands.associateBy { it.name.lowercase() }

    private val samsung = mapOf(
        "KEY_POWER" to 0x02, "KEY_SOURCE" to 0x01, "KEY_MENU" to 0x1A,
        "KEY_VOLUP" to 0x07, "KEY_VOLDOWN" to 0x0B, "KEY_MUTE" to 0x0F,
        "KEY_CHUP" to 0x12, "KEY_CHDOWN" to 0x10,
        "KEY_UP" to 0x60, "KEY_DOWN" to 0x61, "KEY_LEFT" to 0x65, "KEY_RIGHT" to 0x62,
        "KEY_ENTER" to 0x68, "KEY_RETURN" to 0x58, "KEY_HOME" to 0x79,
        "KEY_1" to 0x04, "KEY_2" to 0x05, "KEY_3" to 0x06, "KEY_4" to 0x08, "KEY_5" to 0x09,
        "KEY_6" to 0x0A, "KEY_7" to 0x0C, "KEY_8" to 0x0D, "KEY_9" to 0x0E, "KEY_0" to 0x11,
        "KEY_PLAY" to 0x47, "KEY_PAUSE" to 0x4A, "KEY_STOP" to 0x46, "KEY_REWIND" to 0x45, "KEY_FF" to 0x48,
    )

    /** Códigos LG como aparecem nas tabelas (20DF xx..): o byte é invertido ao transmitir. */
    private val lg = mapOf(
        "KEY_POWER" to 0x10, "KEY_SOURCE" to 0xD0, "KEY_MENU" to 0xC2,
        "KEY_VOLUP" to 0x40, "KEY_VOLDOWN" to 0xC0, "KEY_MUTE" to 0x90,
        "KEY_CHUP" to 0x00, "KEY_CHDOWN" to 0x80,
        "KEY_UP" to 0x02, "KEY_DOWN" to 0x82, "KEY_LEFT" to 0xE0, "KEY_RIGHT" to 0x60,
        "KEY_ENTER" to 0x22, "KEY_RETURN" to 0x14, "KEY_HOME" to 0x3E,
        "KEY_1" to 0x88, "KEY_2" to 0x48, "KEY_3" to 0xC8, "KEY_4" to 0x28, "KEY_5" to 0xA8,
        "KEY_6" to 0x68, "KEY_7" to 0xE8, "KEY_8" to 0x18, "KEY_9" to 0x98, "KEY_0" to 0x08,
        "KEY_PLAY" to 0x0D, "KEY_PAUSE" to 0x5D, "KEY_STOP" to 0x8D, "KEY_REWIND" to 0xF1, "KEY_FF" to 0x71,
    )

    /** Algum código conhecido para esta tecla (para saber se dá para usar o IR como reserva do Wi‑Fi). */
    fun supports(key: String) = available && frames(key).isNotEmpty()

    fun send(key: String) {
        val m = ir ?: return
        val list = frames(key)
        if (list.isEmpty()) return
        worker.execute {
            list.forEachIndexed { i, (freq, p) ->
                runCatching { m.transmit(freq, p) }
                if (i < list.size - 1) Thread.sleep(30)
            }
        }
    }

    /** (frequência, pulsos) de cada marca que tem esta tecla — só a marca escolhida, ou todas no modo universal. */
    private fun frames(key: String): List<Pair<Int, IntArray>> {
        val ids = if (brand == "auto") listOf("samsung", "lg") + others.keys else listOf(brand)
        return ids.mapNotNull { id ->
            when (id) {
                "samsung" -> samsung[key]?.let { 38000 to nec(0x07, 0x07, it, 4500) }
                "lg" -> lg[key]?.let { 38000 to nec(0x04, 0xFB, rev(it), 9000) }
                else -> others[id]?.let { b -> b.keys[key]?.let { encode(b, it) } }
            }
        }
    }

    private fun rev(b: Int) = Integer.reverse(b) ushr 24 and 0xFF

    private fun encode(b: IrCodes.Brand, f: Int): Pair<Int, IntArray>? = when (b.proto) {
        "NEC" -> 38000 to nec(b.dev, if (b.sub < 0) b.dev.inv() and 0xFF else b.sub, f, 9000)
        "RC5" -> 36000 to rc5(b.dev, f)
        "RCA38" -> 38000 to rca38(b.dev, f)
        "PANA" -> 37000 to panasonic(b.dev, b.sub.coerceAtLeast(0), f)
        "SONY12" -> 40000 to sony12(b.dev, f)
        "SHARP" -> 38000 to sharp(b.dev, f)
        "JVC" -> 38000 to jvc(b.dev, f)
        else -> null
    }

    // ---------- Protocolos (tempos em microssegundos; pulsos alternam ligado/desligado, começando ligado) ----------

    private fun lsb(p: MutableList<Int>, v: Int, n: Int, mark: Int, zero: Int, one: Int) {
        for (i in 0 until n) { p += mark; p += if ((v shr i) and 1 == 1) one else zero }
    }

    private fun msb(p: MutableList<Int>, v: Int, n: Int, mark: Int, zero: Int, one: Int) {
        for (i in n - 1 downTo 0) { p += mark; p += if ((v shr i) and 1 == 1) one else zero }
    }

    private fun nec(a1: Int, a2: Int, cmd: Int, lead: Int): IntArray {
        val p = mutableListOf(lead, 4500)
        for (byte in intArrayOf(a1, a2, cmd, cmd.inv() and 0xFF)) lsb(p, byte, 8, 560, 560, 1690)
        p += 560
        return p.toIntArray()
    }

    private var rc5Toggle = 0
    private fun rc5(d: Int, f: Int): IntArray {
        rc5Toggle = rc5Toggle xor 1
        val bits = mutableListOf(1, if (f < 64) 1 else 0, rc5Toggle)
        for (i in 4 downTo 0) bits += (d shr i) and 1
        for (i in 5 downTo 0) bits += (f shr i) and 1
        // Manchester: 1 = desligado→ligado, 0 = ligado→desligado (889 µs cada metade)
        val levels = bits.flatMap { if (it == 1) listOf(false, true) else listOf(true, false) }
        val p = mutableListOf<Int>(); var cur: Boolean? = null
        for (l in levels) { if (l == cur) p[p.size - 1] += 889 else { p += 889; cur = l } }
        if (levels.first().not()) p.removeAt(0)       // pulsos precisam começar ligados
        if (cur == false) p.removeAt(p.size - 1)       // e terminar ligados
        return p.toIntArray()
    }

    private fun rca38(d: Int, f: Int): IntArray {
        val p = mutableListOf(3680, 3680)
        msb(p, d, 4, 460, 920, 1840); msb(p, f, 8, 460, 920, 1840)
        msb(p, d.inv() and 0xF, 4, 460, 920, 1840); msb(p, f.inv() and 0xFF, 8, 460, 920, 1840)
        p += 460
        return p.toIntArray()
    }

    private fun panasonic(d: Int, s: Int, f: Int): IntArray {
        val p = mutableListOf(3456, 1728)
        for (byte in intArrayOf(0x02, 0x20, d, s, f, d xor s xor f)) lsb(p, byte and 0xFF, 8, 432, 432, 1296)
        p += 432
        return p.toIntArray()
    }

    private fun sony12(d: Int, f: Int): IntArray {
        val p = mutableListOf<Int>()
        repeat(3) {
            val start = p.size
            p += 2400; p += 600
            for (i in 0 until 7) { p += if ((f shr i) and 1 == 1) 1200 else 600; p += 600 }
            for (i in 0 until 5) { p += if ((d shr i) and 1 == 1) 1200 else 600; p += 600 }
            val used = p.subList(start, p.size).sum()
            p[p.size - 1] += (45000 - used).coerceAtLeast(600)   // cada quadro dura 45 ms
        }
        p.removeAt(p.size - 1)
        return p.toIntArray()
    }

    private fun sharp(d: Int, f: Int): IntArray {
        val p = mutableListOf<Int>()
        lsb(p, d, 5, 264, 792, 1848); lsb(p, f, 8, 264, 792, 1848); lsb(p, 1, 2, 264, 792, 1848)
        p += 264; p += 43560
        lsb(p, d, 5, 264, 792, 1848); lsb(p, f.inv() and 0xFF, 8, 264, 792, 1848); lsb(p, 2, 2, 264, 792, 1848)
        p += 264
        return p.toIntArray()
    }

    private fun jvc(d: Int, f: Int): IntArray {
        val p = mutableListOf(8400, 4200)
        lsb(p, d, 8, 525, 525, 1575); lsb(p, f, 8, 525, 525, 1575)
        p += 525
        return p.toIntArray()
    }
}
