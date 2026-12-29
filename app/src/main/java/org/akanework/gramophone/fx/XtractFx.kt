package org.akanework.gramophone.fx

import android.content.Context
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.nio.ByteBuffer
import kotlin.math.*

object Fx {
    val freqs = intArrayOf(60, 150, 400, 1000, 2500, 5000, 10000, 15000)
    // название, размер, приглушение верхов, уровень эффекта
    val presets = listOf(
        "Комната" to floatArrayOf(.35f, .5f, .20f), "Клуб" to floatArrayOf(.55f, .4f, .25f),
        "Зал" to floatArrayOf(.75f, .3f, .30f), "Собор" to floatArrayOf(.93f, .2f, .40f),
        "Пластина" to floatArrayOf(.65f, .05f, .30f))

    @Volatile var eqOn = false
    @Volatile var reverbOn = false
    @Volatile var room = .55f
    @Volatile var damp = .4f
    @Volatile var wet = .25f
    val gains = FloatArray(8)
    @Volatile var version = 0

    private fun prefs(c: Context) = c.getSharedPreferences("xtract_fx", Context.MODE_PRIVATE)
    fun load(c: Context) = prefs(c).run {
        eqOn = getBoolean("eq", false); reverbOn = getBoolean("rv", false)
        room = getFloat("room", .55f); damp = getFloat("damp", .4f); wet = getFloat("wet", .25f)
        for (i in 0..7) gains[i] = getFloat("g$i", 0f)
        version++
    }
    fun save(c: Context) {
        version++
        prefs(c).edit().apply {
            putBoolean("eq", eqOn); putBoolean("rv", reverbOn)
            putFloat("room", room); putFloat("damp", damp); putFloat("wet", wet)
            for (i in 0..7) putFloat("g$i", gains[i])
        }.apply()
    }
}

private class Biquad {
    var b0 = 1f; var b1 = 0f; var b2 = 0f; var a1 = 0f; var a2 = 0f
    private var z1 = 0f; private var z2 = 0f
    fun peak(f: Int, db: Float, sr: Int) {
        if (db == 0f || f > sr * .45f) { b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f; return }
        val a = 10f.pow(db / 40f)
        val w = (2 * PI * f / sr).toFloat()
        val al = sin(w) / 2.2f
        val a0 = 1 + al / a
        b0 = (1 + al * a) / a0; b1 = -2 * cos(w) / a0; b2 = (1 - al * a) / a0
        a1 = b1; a2 = (1 - al / a) / a0
    }
    fun run(x: Float): Float {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

private class Reverb(sr: Int, spread: Int) {
    private val combs = intArrayOf(1116, 1277, 1422, 1557).map { FloatArray((it + spread) * sr / 44100) }
    private val alls = intArrayOf(556, 341).map { FloatArray((it + spread) * sr / 44100) }
    private val ci = IntArray(4); private val ai = IntArray(2); private val low = FloatArray(4)
    fun run(x: Float): Float {
        var out = 0f
        val fb = .7f + Fx.room * .28f
        val d = Fx.damp * .6f
        for (n in 0..3) {
            val b = combs[n]; val y = b[ci[n]]
            low[n] = y * (1 - d) + low[n] * d
            b[ci[n]] = x * .15f + low[n] * fb
            ci[n] = (ci[n] + 1) % b.size
            out += y
        }
        for (n in 0..1) {
            val b = alls[n]; val y = b[ai[n]]
            b[ai[n]] = out + y * .5f
            ai[n] = (ai[n] + 1) % b.size
            out = y - out
        }
        return out
    }
}

class XtractProcessor(context: Context) : BaseAudioProcessor() {
    init { Fx.load(context) }
    private var eq = emptyArray<Array<Biquad>>()
    private var rv = emptyArray<Reverb>()
    private var key = ""
    private var seen = -1
    private var wasReverb = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }

    override fun queueInput(inputBuffer: ByteBuffer) {        if (!inputBuffer.hasRemaining()) return
        val out = replaceOutputBuffer(inputBuffer.remaining())
        val ch = inputAudioFormat.channelCount
        val sr = inputAudioFormat.sampleRate
        val eqOn = Fx.eqOn
        val rvOn = Fx.reverbOn
        if (key != "$sr/$ch") {
            key = "$sr/$ch"; seen = -1
            eq = Array(ch) { Array(8) { Biquad() } }
            rv = Array(ch) { Reverb(sr, it * 23) }
        }
        if (rvOn && !wasReverb) rv = Array(ch) { Reverb(sr, it * 23) }
        wasReverb = rvOn
        if (seen != Fx.version) {
            seen = Fx.version
            for (c in eq) for (i in 0..7) c[i].peak(Fx.freqs[i], Fx.gains[i], sr)
        }
        // запас по громкости, чтобы подъём полос не давал хрип
        val pre = if (eqOn) 10f.pow(-max(0f, Fx.gains.max()) / 20f) else 1f
        if (!eqOn && !rvOn) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        val enc = inputAudioFormat.encoding
        var c = 0
        while (inputBuffer.hasRemaining()) {
            var x = pre * when (enc) {
                C.ENCODING_PCM_16BIT -> inputBuffer.short / 32768f
                C.ENCODING_PCM_24BIT -> {
                    val lo = inputBuffer.get().toInt() and 255
                    val mid = inputBuffer.get().toInt() and 255
                    val hi = inputBuffer.get().toInt()
                    (lo or (mid shl 8) or (hi shl 16)) / 8388608f
                }
                C.ENCODING_PCM_32BIT -> inputBuffer.int / 2147483648f
                else -> inputBuffer.float
            }
            if (eqOn) for (f in eq[c]) x = f.run(x)
            if (rvOn) x = x * (1 - Fx.wet * .5f) + rv[c].run(x) * Fx.wet
            x = x.coerceIn(-1f, 1f)
            when (enc) {
                C.ENCODING_PCM_16BIT -> out.putShort((x * 32767f).toInt().toShort())
                C.ENCODING_PCM_24BIT -> {
                    val v = (x * 8388607f).toInt()
                    out.put(v.toByte()); out.put((v shr 8).toByte()); out.put((v shr 16).toByte())
                }
                C.ENCODING_PCM_32BIT -> out.putInt((x * 2147483647.0).toInt())
                else -> out.putFloat(x)
            }
            c = (c + 1) % ch
        }
        out.flip()
    }
}

class FxActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(com.google.android.material.R.style.Theme_Material3_DynamicColors_DayNight)
        super.onCreate(savedInstanceState)
        Fx.load(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48)
        }
        fun label(t: String) = box.addView(TextView(this).apply { text = t })
        fun toggle(t: String, on: Boolean, set: (Boolean) -> Unit) =
            box.addView(MaterialSwitch(this).apply {
                text = t; isChecked = on
                setOnCheckedChangeListener { _, v -> set(v); Fx.save(context) }
            })
        fun slider(t: String, from: Float, to: Float, v: Float, set: (Float) -> Unit): Slider {
            label(t)
            return Slider(this).apply {
                valueFrom = from; valueTo = to; value = v.coerceIn(from, to)
                addOnChangeListener { _, x, user -> if (user) { set(x); Fx.save(context) } }
                box.addView(this)
            }
        }
        toggle("Эквалайзер, 8 полос (±12 дБ)", Fx.eqOn) { Fx.eqOn = it }
        val bands = Fx.freqs.mapIndexed { i, f ->
            slider("$f Гц", -12f, 12f, Fx.gains[i]) { Fx.gains[i] = it }
        }
        box.addView(Button(this).apply {
            text = "Сбросить эквалайзер"
            setOnClickListener {
                Fx.gains.fill(0f); bands.forEach { it.value = 0f }; Fx.save(context)
            }
        })
        toggle("Реверберация", Fx.reverbOn) { Fx.reverbOn = it }
        val presetRow = LinearLayout(this)
        box.addView(HorizontalScrollView(this).apply { addView(presetRow) })
        val r = slider("Размер помещения", 0f, 1f, Fx.room) { Fx.room = it }
        val d = slider("Приглушение верхов", 0f, 1f, Fx.damp) { Fx.damp = it }
        val w = slider("Уровень эффекта", 0f, 1f, Fx.wet) { Fx.wet = it }
        Fx.presets.forEach { (name, p) ->
            presetRow.addView(Button(this).apply {
                text = name
                setOnClickListener {
                    Fx.room = p[0]; Fx.damp = p[1]; Fx.wet = p[2]
                    r.value = p[0]; d.value = p[1]; w.value = p[2]
                    Fx.save(context)
                }
            })
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
    }
}
