package org.akanework.gramophone.fx

import android.content.Context
import android.content.res.Configuration
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import com.google.android.material.color.MaterialColors
import com.google.common.util.concurrent.ListenableFuture
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.LabelFormatter
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.audio.AudioOutputProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

object Fx {
    val freqs = intArrayOf(60, 150, 400, 1000, 2500, 5000, 10000, 15000)
    private val defaults = mapOf(
        "pre" to 0f, "q" to 1.1f, "bass" to 0f, "treble" to 0f,
        "g0" to 0f, "g1" to 0f, "g2" to 0f, "g3" to 0f, "g4" to 0f, "g5" to 0f, "g6" to 0f, "g7" to 0f,
        "room" to .55f, "damp" to .4f, "wet" to .25f, "dry" to .9f, "delay" to 0f, "cut" to 100f, "rw" to 1f,
        "vol" to 0f, "width" to 1f, "bal" to 0f)
    private val values = ConcurrentHashMap(defaults)
    private val flags = ConcurrentHashMap(mapOf(
        "eq" to false, "rv" to false, "snd" to false, "mono" to false, "safe" to true))
    @Volatile var version = 0

    operator fun get(k: String) = values[k]!!
    operator fun set(k: String, v: Float) { values[k] = v; version++ }
    fun on(k: String) = flags[k]!!
    fun flag(k: String, v: Boolean) { flags[k] = v; version++ }
    fun reset(keys: List<String>) { keys.forEach { values[it] = defaults[it]!! }; version++ }

    private fun prefs(c: Context) = c.getSharedPreferences("xtract_fx", Context.MODE_PRIVATE)
    fun load(c: Context) {
        val p = prefs(c)
        defaults.forEach { (k, v) -> values[k] = p.getFloat(k, v) }
        flags.keys.forEach { flags[it] = p.getBoolean(it, flags[it]!!) }
        version++
    }
    fun save(c: Context) = prefs(c).edit().apply {
        values.forEach { (k, v) -> putFloat(k, v) }
        flags.forEach { (k, v) -> putBoolean(k, v) }
    }.apply()
}

// запас звука около 0,2 с, чтобы эффекты отзывались быстрее
private const val BUFFER_MS = 200

fun smallBuffer(builder: AudioTrack.Builder, config: AudioOutputProvider.OutputConfig) {
    val sample = when (config.encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> return
    }
    val min = AudioTrack.getMinBufferSize(config.sampleRate, config.channelMask, config.encoding)
    if (min <= 0) return
    val frame = sample * Integer.bitCount(config.channelMask)
    val wanted = config.sampleRate * BUFFER_MS / 1000 * frame
    builder.setBufferSizeInBytes(maxOf(min, wanted))
}

private class Biquad {
    private var b0 = 1f; private var b1 = 0f; private var b2 = 0f
    private var a1 = 0f; private var a2 = 0f; private var z1 = 0f; private var z2 = 0f
    // type: 0 полоса, -1 полка басов, 1 полка верхов
    fun set(type: Int, f: Int, db: Float, q: Float, sr: Int) {
        if (db == 0f || f > sr * .45f) { b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f; return }
        val a = 10f.pow(db / 40f)
        val w = (2 * PI * f / sr).toFloat()
        val cs = cos(w)
        val a0: Float
        if (type == 0) {
            val al = sin(w) / (2 * q)
            a0 = 1 + al / a
            b0 = 1 + al * a; b1 = -2 * cs; b2 = 1 - al * a
            a1 = -2 * cs; a2 = 1 - al / a
        } else {
            val k = 2 * sqrt(a) * sin(w) / 1.414f
            val s = -type.toFloat()
            a0 = (a + 1) + s * (a - 1) * cs + k
            b0 = a * ((a + 1) - s * (a - 1) * cs + k)
            b1 = s * 2 * a * ((a - 1) - s * (a + 1) * cs)
            b2 = a * ((a + 1) - s * (a - 1) * cs - k)
            a1 = -s * 2 * ((a - 1) + s * (a + 1) * cs)
            a2 = (a + 1) + s * (a - 1) * cs - k
        }
        b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0
    }
    fun run(x: Float): Float {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

private class Reverb(private val sr: Int, spread: Int) {
    private val combs = intArrayOf(1116, 1277, 1422, 1557).map { FloatArray((it + spread) * sr / 44100) }
    private val alls = intArrayOf(556, 341).map { FloatArray((it + spread) * sr / 44100) }
    private val ci = IntArray(4); private val ai = IntArray(2); private val low = FloatArray(4)
    private val line = FloatArray(sr / 5); private var li = 0; private var hp = 0f
    private var fb = 0f; private var d = 0f; private var delay = 0; private var cut = 0f
    fun update() {
        fb = .7f + Fx["room"] * .28f
        d = Fx["damp"] * .6f
        delay = (Fx["delay"] * sr / 1000).toInt().coerceIn(0, line.size - 1)
        cut = 1 - exp((-2 * PI * Fx["cut"] / sr).toFloat())
    }
    fun run(x: Float): Float {
        line[li] = x
        val late = line[(li - delay + line.size) % line.size]
        li = (li + 1) % line.size
        hp += cut * (late - hp)
        val input = (late - hp) * .15f
        var out = 0f
        for (n in 0..3) {
            val b = combs[n]; val y = b[ci[n]]
            low[n] = y * (1 - d) + low[n] * d
            b[ci[n]] = input + low[n] * fb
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
    private var frame = FloatArray(0)
    private var tail = FloatArray(0)
    @Volatile private var key = ""
    private var seen = -1
    private var wasReverb = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }

    // переключение трека или перемотка: забываем хвост
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onFlush() { key = "" }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val out = replaceOutputBuffer(inputBuffer.remaining())
        val ch = inputAudioFormat.channelCount
        val sr = inputAudioFormat.sampleRate
        val enc = inputAudioFormat.encoding
        val eqOn = Fx.on("eq"); val rvOn = Fx.on("rv"); val snd = Fx.on("snd")
        if (key != "$sr/$ch" || (rvOn && !wasReverb)) {
            key = "$sr/$ch"; seen = -1
            eq = Array(ch) { Array(10) { Biquad() } }
            rv = Array(ch) { Reverb(sr, it * 23) }
            frame = FloatArray(ch); tail = FloatArray(ch)
        }
        wasReverb = rvOn
        if (!eqOn && !rvOn && !snd) {
            out.put(inputBuffer); out.flip(); return
        }
        if (seen != Fx.version) {
            seen = Fx.version
            for (c in eq) {
                for (i in 0..7) c[i].set(0, Fx.freqs[i], Fx["g$i"], Fx["q"], sr)
                c[8].set(-1, 100, Fx["bass"], 1f, sr)
                c[9].set(1, 8000, Fx["treble"], 1f, sr)
            }
            rv.forEach { it.update() }
        }
        var boost = max(Fx["bass"], Fx["treble"])
        for (i in 0..7) boost = max(boost, Fx["g$i"])
        val head = if (Fx.on("safe")) max(0f, boost) else 0f
        val pre = if (eqOn) 10f.pow((Fx["pre"] - head) / 20f) else 1f
        val vol = if (snd) 10f.pow(Fx["vol"] / 20f) else 1f
        val wet = Fx["wet"]; val dry = Fx["dry"]; val rw = Fx["rw"]
        val width = if (Fx.on("mono")) 0f else Fx["width"]
        val bal = Fx["bal"]
        while (inputBuffer.hasRemaining()) {
            for (c in 0 until ch) {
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
                frame[c] = x
                if (rvOn) tail[c] = rv[c].run(x)
            }
            if (rvOn) {
                if (ch == 2) stereo(tail, rw)
                for (c in 0 until ch) frame[c] = frame[c] * dry + tail[c] * wet
            }
            if (snd && ch == 2) {
                stereo(frame, width)
                frame[0] *= min(1f, 1 - bal); frame[1] *= min(1f, 1 + bal)
            }
            for (c in 0 until ch) {
                var x = frame[c] * vol
                // мягкий ограничитель вместо хрипа
                if (abs(x) > .9f) x = sign(x) * (.9f + .1f * tanh((abs(x) - .9f) / .1f))
                when (enc) {
                    C.ENCODING_PCM_16BIT -> out.putShort((x * 32767f).toInt().toShort())
                    C.ENCODING_PCM_24BIT -> {
                        val v = (x * 8388607f).toInt()
                        out.put(v.toByte()); out.put((v shr 8).toByte()); out.put((v shr 16).toByte())
                    }
                    C.ENCODING_PCM_32BIT -> out.putInt((x * 2147483647.0).toInt())
                    else -> out.putFloat(x)
                }
            }
        }
        out.flip()
    }

    private fun stereo(a: FloatArray, w: Float) {
        val m = (a[0] + a[1]) / 2
        val s = (a[0] - a[1]) / 2 * w
        a[0] = m + s; a[1] = m - s
    }
}

// запоминает, с какими настройками цвета красится сам плеер
object Art {
    @Volatile var options: DynamicColorsOptions? = null
    @Volatile var changed: (() -> Unit)? = null

    @JvmStatic fun wrap(context: Context): Context = DynamicColors.wrapContextIfAvailable(context)
    @JvmStatic fun wrap(context: Context, theme: Int): Context =
        DynamicColors.wrapContextIfAvailable(context, theme)
    @JvmStatic fun wrap(context: Context, o: DynamicColorsOptions): Context {
        val seed = o.contentBasedSeedColor
        if (seed != null && seed != options?.contentBasedSeedColor) {
            options = o
            Handler(Looper.getMainLooper()).post { changed?.invoke() }
        }
        return DynamicColors.wrapContextIfAvailable(context, o)
    }
}

class FxActivity : AppCompatActivity() {
    private val refresh = mutableListOf<() -> Unit>()
    private lateinit var ui: Context
    private var player: ListenableFuture<MediaController>? = null
    private var cover: String? = null
    private var note: String? = null
    private var lastArt: Bitmap? = null
    private var scroll: ScrollView? = null
    private val opened = mutableSetOf<Int>()
    private var extras = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun sync() { Fx.save(this); refresh.forEach { it() } }
    private fun column() = LinearLayout(ui).apply { orientation = LinearLayout.VERTICAL }
    // в тёмной теме фон чисто чёрный (AMOLED)
    private fun surface(attr: Int) =
        if (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            android.graphics.Color.BLACK else color(attr)

    private fun color(attr: Int) = MaterialColors.getColor(ui, attr, 0)

    override fun onStart() {
        super.onStart()
        Art.changed = { render(lastArt) }
        val token = SessionToken.getAllServiceTokens(this).firstOrNull { it.packageName == packageName }
            ?: return render(null, "сервис плеера не найден")
        val future = MediaController.Builder(this, token).buildAsync()
        player = future
        future.addListener({
            if (player === future) runCatching<Unit> {
                val p = future.get()
                p.addListener(object : Player.Listener {
                    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = tint(mediaMetadata)
                })
                tint(p.mediaMetadata)
            }.onFailure { render(null, "нет связи с плеером: ${it.javaClass.simpleName}") }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        Art.changed = null
        player?.let { MediaController.releaseFuture(it) }
        player = null
        super.onStop()
    }

    // акцент берём из обложки играющего трека
    private fun tint(meta: MediaMetadata) {
        val title = meta.title?.toString() ?: return render(null, "плеер не передал песню")
        if (title == cover) return
        // трек сменился при открытом экране: прежние цвета плеера устарели
        if (cover != null) Art.options = null
        cover = title
        Thread {
            val art = findArt(title)
                ?: meta.artworkData?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            runOnUiThread {
                if (cover != title || isDestroyed) return@runOnUiThread
                val uri = meta.artworkUri
                if (art != null) render(art)
                else if (uri == null) render(null, "обложка не найдена")
                else SingletonImageLoader.get(this).enqueue(ImageRequest.Builder(this)
                    .data(uri).size(256).allowHardware(false)
                    .target(onSuccess = { if (cover == title) render(it.toBitmap()) },
                        onError = { if (cover == title) render(null, "обложка не открылась") })
                    .build())
            }
        }.start()
    }

    private fun findArt(title: String): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT < 29) return@runCatching null
        val all = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        contentResolver.query(all, arrayOf(MediaStore.Audio.Media._ID),
            "title=? OR _display_name LIKE ?", arrayOf(title, "$title.%"), null)?.use {
            if (!it.moveToFirst()) null else contentResolver
                .loadThumbnail(ContentUris.withAppendedId(all, it.getLong(0)), Size(256, 256), null)
                .copy(Bitmap.Config.ARGB_8888, false)
        }
    }.getOrNull()

    private fun render(art: Bitmap?, problem: String? = null) {
        lastArt = art
        val options = Art.options ?: art?.let { DynamicColorsOptions.Builder().setContentBasedSource(it).build() }
        note = if (options == null) problem else null
        val base = ContextThemeWrapper(this, com.google.android.material.R.style.Theme_Material3_DynamicColors_DayNight)
        ui = if (options == null) base else DynamicColors.wrapContextIfAvailable(base, options)
        val y = scroll?.scrollY ?: 0
        refresh.clear(); extras = 0
        build()
        scroll?.post { scroll?.scrollTo(0, y) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(com.google.android.material.R.style.Theme_Material3_DynamicColors_DayNight)
        super.onCreate(savedInstanceState)
        Fx.load(this)
        supportActionBar?.hide()
        render(null)
    }

    private fun build() {
        val page = column().apply { setPadding(dp(12), dp(12), dp(12), dp(32)) }

        val gains = (0..7).map { "g$it" }
        val extraEq = listOf("bass", "treble", "pre", "q")
        card(page, "Эквалайзер", "eq") { box ->
            chips(box, gains, listOf(
                "Ровный" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
                "Бас" to floatArrayOf(7f, 5f, 2f, 0f, 0f, 0f, 0f, 0f),
                "Вокал" to floatArrayOf(-3f, -2f, 0f, 3f, 4f, 2f, 0f, -1f),
                "Рок" to floatArrayOf(4f, 3f, -1f, -2f, 1f, 3f, 4f, 3f),
                "Электро" to floatArrayOf(6f, 4f, 0f, -2f, 0f, 2f, 4f, 5f)))
            bands(box)
            extra(box) {
                slider(it, "Бас", "bass", -12f, 12f)
                slider(it, "Верха", "treble", -12f, 12f)
                slider(it, "Предусиление", "pre", -12f, 6f)
                slider(it, "Узость полос", "q", .4f, 4f)
                toggle(it, "Защита от перегруза", "safe")
            }
            reset(box, "Сбросить эквалайзер", gains + extraEq)
        }

        val reverb = listOf("room", "damp", "wet", "dry", "delay", "cut", "rw")
        card(page, "Реверберация", "rv") { box ->
            chips(box, reverb, listOf(
                "Комната" to floatArrayOf(.35f, .5f, .2f, .95f, 5f, 150f, .8f),
                "Ванная" to floatArrayOf(.45f, .1f, .35f, .85f, 0f, 250f, .7f),
                "Клуб" to floatArrayOf(.55f, .4f, .25f, .9f, 15f, 120f, 1f),
                "Зал" to floatArrayOf(.75f, .3f, .3f, .85f, 30f, 120f, 1f),
                "Собор" to floatArrayOf(.93f, .2f, .4f, .8f, 60f, 100f, 1.3f),
                "Пластина" to floatArrayOf(.65f, .05f, .3f, .9f, 0f, 200f, 1.2f),
                "Космос" to floatArrayOf(1f, .15f, .5f, .7f, 100f, 180f, 1.6f)))
            slider(box, "Размер", "room", 0f, 1f)
            slider(box, "Уровень эха", "wet", 0f, 1f)
            extra(box) {
                slider(it, "Приглушение верхов", "damp", 0f, 1f)
                slider(it, "Прямой звук", "dry", 0f, 1f)
                slider(it, "Задержка, мс", "delay", 0f, 190f)
                slider(it, "Срез басов, Гц", "cut", 20f, 1000f)
                slider(it, "Ширина эха", "rw", 0f, 2f)
            }
            reset(box, "Сбросить реверб", reverb)
        }

        val sound = listOf("vol", "width", "bal")
        card(page, "Обработка звука", "snd") { box ->
            slider(box, "Громкость, дБ", "vol", -12f, 12f)
            slider(box, "Ширина стерео", "width", 0f, 2f)
            slider(box, "Баланс", "bal", -1f, 1f)
            toggle(box, "Моно", "mono")
            reset(box, "Сбросить звук", sound) { Fx.flag("mono", false) }
        }

        reset(page, "Сбросить все эффекты", gains + extraEq + reverb + sound) {
            Fx.flag("mono", false); Fx.flag("safe", true)
        }
        note?.let { page.addView(TextView(ui).apply { text = "Цвет обложки: $it"; textSize = 12f }) }
        val list = ScrollView(ui).apply { addView(page) }
        scroll = list
        setContentView(FrameLayout(ui).apply {
            setBackgroundColor(surface(com.google.android.material.R.attr.colorSurface))
            fun pad(v: View, insets: WindowInsetsCompat) {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            ViewCompat.getRootWindowInsets(window.decorView)?.let { pad(this, it) }
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets -> pad(v, insets); insets }
            addView(list)
        })
        ViewCompat.requestApplyInsets(window.decorView)
    }

    private fun card(page: LinearLayout, title: String, k: String, fill: (LinearLayout) -> Unit) {
        val box = column().apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }
        toggle(box, title, k, 20f)
        fill(box)
        page.addView(MaterialCardView(ui).apply {
            radius = dp(28).toFloat(); strokeWidth = 0; cardElevation = 0f
            setCardBackgroundColor(surface(com.google.android.material.R.attr.colorSurfaceContainer))
            addView(box)
        },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun toggle(box: LinearLayout, t: String, k: String, size: Float = 16f) {
        val s = MaterialSwitch(ui).apply {
            text = t; textSize = size; isChecked = Fx.on(k)
            setOnCheckedChangeListener { _, v -> Fx.flag(k, v); Fx.save(context) }
        }
        refresh += { s.isChecked = Fx.on(k) }
        box.addView(s, LinearLayout.LayoutParams(-1, -2))
    }

    private fun slider(box: LinearLayout, t: String, k: String, from: Float, to: Float) {
        val label = TextView(ui)
        val s = Slider(ui).apply { valueFrom = from; valueTo = to; labelBehavior = LabelFormatter.LABEL_GONE }
        val show = { label.text = "$t: " + (if (to > 100f) "%.0f" else "%.1f").format(Fx[k]) }
        s.addOnChangeListener { _, x, user -> if (user) { Fx[k] = x; Fx.save(this); sync() } }
        refresh += { s.value = Fx[k].coerceIn(from, to); show() }
        s.value = Fx[k].coerceIn(from, to); show()
        box.addView(label); box.addView(s)
    }

    private fun bands(box: LinearLayout) {
        val row = LinearLayout(ui).apply { clipChildren = false; setPadding(0, dp(8), 0, dp(8)) }
        listOf("60", "150", "400", "1к", "2.5к", "5к", "10к", "15к").forEachIndexed { i, name ->
            val k = "g$i"
            fun text(t: String) = TextView(ui).apply { text = t; textSize = 11f; gravity = Gravity.CENTER }
            val value = text("").apply {
                textSize = 13f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(color(androidx.appcompat.R.attr.colorPrimary))
            }
            val s = Slider(ui).apply {
                valueFrom = -15f; valueTo = 15f; rotation = 270f; thumbHeight = dp(28); labelBehavior = LabelFormatter.LABEL_GONE
                setOnTouchListener { v, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) v.parent.requestDisallowInterceptTouchEvent(true)
                    false
                }
            }
            val show = { s.value = Fx[k].coerceIn(-15f, 15f); value.text = "%.0f".format(Fx[k]) }
            s.addOnChangeListener { _, x, user -> if (user) { Fx[k] = x; sync() } }
            refresh += show
            show()
            val frame = FrameLayout(ui).apply {
                clipChildren = false
                addView(s, FrameLayout.LayoutParams(dp(200), dp(48), Gravity.CENTER))
            }
            val col = column().apply {
                clipChildren = false
                addView(value, LinearLayout.LayoutParams(-1, -2))
                addView(frame, LinearLayout.LayoutParams(-1, dp(200)))
                addView(text(name), LinearLayout.LayoutParams(-1, -2))
            }
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun chips(box: LinearLayout, keys: List<String>, list: List<Pair<String, FloatArray>>) {
        val group = ChipGroup(ui)
        list.forEach { (name, v) ->
            val chip = Chip(ui).apply {
                setChipDrawable(ChipDrawable.createFromAttributes(
                    context, null, 0, com.google.android.material.R.style.Widget_Material3_Chip_Filter))
                text = name; isCheckable = true
                chipStrokeWidth = 0f
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(color(com.google.android.material.R.attr.colorSecondaryContainer),
                        color(com.google.android.material.R.attr.colorSurfaceContainerHighest)))
                setOnClickListener { keys.forEachIndexed { i, k -> Fx[k] = v[i] }; sync() }
            }
            val mark = { chip.isChecked = keys.indices.all { abs(Fx[keys[it]] - v[it]) < .01f } }
            refresh += mark
            mark()
            group.addView(chip)
        }
        box.addView(group)
    }

    private fun extra(box: LinearLayout, fill: (LinearLayout) -> Unit) {
        val id = extras++
        val inner = column().apply { visibility = if (id in opened) View.VISIBLE else View.GONE }
        fill(inner)
        box.addView(button("Дополнительно") {
            if (!opened.remove(id)) opened.add(id)
            inner.visibility = if (id in opened) View.VISIBLE else View.GONE
        })
        box.addView(inner)
    }

    private fun reset(box: LinearLayout, t: String, keys: List<String>, also: () -> Unit = {}) =
        box.addView(button(t) { Fx.reset(keys); also(); sync() })

    private fun button(t: String, action: () -> Unit) =
        MaterialButton(ui).apply {
            backgroundTintList = ColorStateList.valueOf(color(com.google.android.material.R.attr.colorSecondaryContainer))
            setTextColor(color(com.google.android.material.R.attr.colorOnSecondaryContainer))
            text = t; setOnClickListener { action() }
        }
}
