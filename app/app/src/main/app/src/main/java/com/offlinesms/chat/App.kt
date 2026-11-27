package com.offlinesms.chat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.*
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.telephony.SmsManager
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import java.io.File
import kotlin.math.*
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject

object Bus { var listener: (() -> Unit)? = null }

object Store {
    // کلید گفتگو: ۹ رقم آخر شماره، تا 0912... و +98912... یکی حساب شوند
    fun key(n: String) = n.filter { it.isDigit() }.takeLast(9)

    fun all(c: Context): JSONArray =
        JSONArray(c.getSharedPreferences("chat", 0).getString("m", "[]"))

    @Synchronized
    fun add(c: Context, num: String, out: Boolean, text: String, file: String? = null) {
        val a = all(c)
        a.put(JSONObject().put("k", key(num)).put("n", num).put("o", out)
            .put("t", text).put("f", file ?: "").put("ts", System.currentTimeMillis()))
        c.getSharedPreferences("chat", 0).edit().putString("m", a.toString()).apply()
    }

    fun chat(c: Context, k: String): List<JSONObject> {
        val a = all(c)
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.getString("k") == k }
    }
}

class SmsReceiver : BroadcastReceiver() {
    private val voice = Regex("^VM([0-9a-f]{4}):(\\d+)/(\\d+):([A-Za-z0-9+/=]+)$")

    override fun onReceive(ctx: Context, intent: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val by = LinkedHashMap<String, StringBuilder>()
        for (m in msgs) by.getOrPut(m.originatingAddress ?: "?") { StringBuilder() }.append(m.messageBody ?: "")
        for ((num, sb) in by) {
            val text = sb.toString()
            val m = voice.matchEntire(text.trim())
            if (m != null) {
                handleVoice(ctx, num, m.groupValues[1], m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4])
            } else {
                Store.add(ctx, num, false, text)
                notify(ctx, num, text)
            }
        }
        Bus.listener?.invoke()
    }

    private fun handleVoice(ctx: Context, num: String, id: String, i: Int, n: Int, data: String) {
        val sp = ctx.getSharedPreferences("vp", 0)
        val key = Store.key(num) + id
        val o = JSONObject(sp.getString(key, "{}") ?: "{}")
        o.put(i.toString(), data)
        sp.edit().putString(key, o.toString()).apply()
        if (o.length() == n) {
            val b64 = (1..n).joinToString("") { o.optString(it.toString(), "") }
            try {
                val f = File(ctx.filesDir, "v_" + id + ".bin")
                f.writeBytes(Base64.decode(b64, Base64.NO_WRAP))
                Store.add(ctx, num, false, "", f.path)
                notify(ctx, num, "🎤 پیام صوتی")
            } catch (e: Exception) { }
            sp.edit().remove(key).apply()
        }
    }

    private fun notify(ctx: Context, num: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel("sms", "پیام‌ها", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, "sms") else Notification.Builder(ctx)
        nm.notify(num.hashCode(), b.setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(num).setContentText(text).setContentIntent(pi).setAutoCancel(true).build())
    }
}

/** وکُدر LPC خیلی کم‌حجم: حدود ۱.۴ کیلوبیت بر ثانیه (~۱۸۰ بایت در ثانیه) */
object Vocoder {
    const val FL = 240                 // ۳۰ میلی‌ثانیه در ۸۰۰۰ هرتز
    private const val ORD = 8
    private val KB = intArrayOf(5, 5, 4, 4, 4, 3, 3, 3)
    private const val PMIN = 20
    private const val PMAX = 147

    private class BW {
        val out = java.io.ByteArrayOutputStream(); var cur = 0; var n = 0
        fun put(v: Int, bits: Int) {
            for (i in bits - 1 downTo 0) {
                cur = (cur shl 1) or ((v shr i) and 1); n++
                if (n == 8) { out.write(cur); cur = 0; n = 0 }
            }
        }
        fun done(): ByteArray { if (n > 0) out.write(cur shl (8 - n)); return out.toByteArray() }
    }

    private class BR(val d: ByteArray) {
        var pos = 0
        fun get(bits: Int): Int {
            var v = 0
            for (i in 0 until bits) {
                val byte = pos shr 3
                val bit = if (byte < d.size) (d[byte].toInt() shr (7 - (pos and 7))) and 1 else 0
                v = (v shl 1) or bit; pos++
            }
            return v
        }
    }

    private fun stepUp(ks: DoubleArray): DoubleArray {
        var a = DoubleArray(ORD + 1); a[0] = 1.0
        for (i in 1..ORD) {
            val n = a.copyOf()
            for (j in 1 until i) n[j] = a[j] + ks[i - 1] * a[i - j]
            n[i] = ks[i - 1]; a = n
        }
        return a
    }

    private fun levinson(r: DoubleArray): DoubleArray {
        var a = DoubleArray(ORD + 1); a[0] = 1.0
        var e = r[0]; val ks = DoubleArray(ORD)
        for (i in 1..ORD) {
            var acc = r[i]
            for (j in 1 until i) acc += a[j] * r[i - j]
            var k = if (e > 1e-9) -acc / e else 0.0
            k = max(-0.98, min(0.98, k))
            val n = a.copyOf()
            for (j in 1 until i) n[j] = a[j] + k * a[i - j]
            n[i] = k; a = n; e *= (1 - k * k); ks[i - 1] = k
        }
        return ks
    }

    private fun qk(k: Double, b: Int): Int {
        val l = (1 shl b) - 1
        return ((asin(k.coerceIn(-1.0, 1.0)) / (PI / 2) + 1) / 2 * l).roundToInt()
    }

    private fun dqk(q: Int, b: Int): Double {
        val l = (1 shl b) - 1
        return sin((q.toDouble() / l * 2 - 1) * PI / 2).coerceIn(-0.98, 0.98)
    }

    private fun corr(e: DoubleArray, L: Int): Double {
        var uv = 0.0; var uu = 0.0; var vv = 0.0
        for (n in 0 until FL - L) { uv += e[n] * e[n + L]; uu += e[n] * e[n]; vv += e[n + L] * e[n + L] }
        val d = sqrt(uu * vv)
        return if (d > 1e-9) uv / d else 0.0
    }

    fun seconds(path: String): Int {
        val f = java.io.File(path)
        if (!f.exists()) return 0
        val h = ByteArray(2)
        f.inputStream().use { it.read(h) }
        return (((h[0].toInt() and 255) shl 8) or (h[1].toInt() and 255)) * FL / 8000
    }

    fun encode(s: ShortArray): ByteArray {
        val nf = s.size / FL
        val p = DoubleArray(s.size)
        for (i in s.indices) p[i] = s[i] - (if (i > 0) 0.9375 * s[i - 1] else 0.0)
        val w = DoubleArray(FL) { 0.54 - 0.46 * cos(2 * PI * it / (FL - 1)) }
        val bw = BW(); bw.put(nf, 16)
        val xw = DoubleArray(FL); val e = DoubleArray(FL); val r = DoubleArray(ORD + 1)
        for (f in 0 until nf) {
            val o = f * FL
            for (n in 0 until FL) xw[n] = p[o + n] * w[n]
            for (i in 0..ORD) { var acc = 0.0; for (n in 0 until FL - i) acc += xw[n] * xw[n + i]; r[i] = acc }
            if (r[0] < 1e3) {   // سکوت
                bw.put(0, 1); bw.put(0, 5)
                for (b in KB) bw.put((1 shl b) / 2, b)
                continue
            }
            r[0] *= 1.0001
            val ks = levinson(r); val a = stepUp(ks)
            var sum = 0.0
            for (n in 0 until FL) {
                var acc = p[o + n]
                for (j in 1..ORD) if (o + n - j >= 0) acc += a[j] * p[o + n - j]
                e[n] = acc; sum += acc * acc
            }
            val g = sqrt(sum / FL)
            val gq = (ln(g + 1) / ln(2.0) * 2).roundToInt().coerceIn(0, 31)
            var best = 0.0; var bl = 0
            for (L in PMIN..PMAX) { val c = corr(e, L); if (c > best) { best = c; bl = L } }
            if (bl / 2 >= PMIN && corr(e, bl / 2) > 0.85 * best) bl /= 2
            val voiced = if (best > 0.3) 1 else 0
            bw.put(voiced, 1); bw.put(gq, 5)
            if (voiced == 1) bw.put(bl - PMIN, 7)
            for (i in 0 until ORD) bw.put(qk(ks[i], KB[i]), KB[i])
        }
        return bw.done()
    }

    fun decode(d: ByteArray): ShortArray {
        if (d.size < 2) return ShortArray(0)
        val br = BR(d)
        val nf = min(br.get(16), 1000)
        val out = ShortArray(nf * FL)
        val mem = DoubleArray(ORD)
        var phase = 0; var last = 0.0; var idx = 0
        val rnd = java.util.Random(1)
        for (f in 0 until nf) {
            val v = br.get(1); val gq = br.get(5)
            val pl = if (v == 1) br.get(7) else 0
            val ks = DoubleArray(ORD)
            for (i in 0 until ORD) ks[i] = dqk(br.get(KB[i]), KB[i])
            val a = stepUp(ks)
            val g = if (gq > 0) 2.0.pow(gq / 2.0) - 1 else 0.0
            val per = pl + PMIN
            for (n in 0 until FL) {
                var ex = 0.0
                if (v == 1) {
                    phase++
                    if (phase >= per) { phase = 0; ex = g * sqrt(per.toDouble()) }
                } else {
                    ex = g * sqrt(3.0) * (rnd.nextDouble() * 2 - 1)
                }
                var y = ex
                for (j in 1..ORD) y -= a[j] * mem[j - 1]
                for (j in ORD - 1 downTo 1) mem[j] = mem[j - 1]
                mem[0] = y
                last = y + 0.9375 * last
                out[idx++] = last.coerceIn(-32768.0, 32767.0).toInt().toShort()
            }
        }
        return out
    }
}

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private var curKey: String? = null
    private var curNum = ""
    private var msgBox: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var micBtn: Button? = null
    @Volatile private var recording = false
    private val pcmBuf = ShortArray(8000 * 15)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#F0F2F5"))
        }
        setContentView(root)
        askPermissions()
        showList()
    }

    override fun onResume() { super.onResume(); Bus.listener = { refresh() }; refresh() }
    override fun onPause() { super.onPause(); Bus.listener = null }
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (curKey != null) showList() else super.onBackPressed() }

    private fun askPermissions() {
        val p = mutableListOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
        val need = p.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    private fun refresh() { if (curKey == null) showList() else fillMessages() }

    private fun header(title: String, back: Boolean): View = TextView(this).apply {
        text = (if (back) "›  " else "") + title
        textSize = 18f; setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor("#075E54"))
        setPadding(dp(16), dp(14), dp(16), dp(14))
        if (back) setOnClickListener { showList() }
    }

    private fun bubble(text: String, bg: String, onClick: (() -> Unit)? = null) = TextView(this).apply {
        this.text = text; textSize = 16f; setTextColor(Color.BLACK)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor(bg)) }
        if (onClick != null) setOnClickListener { onClick() }
    }

    private fun showList() {
        curKey = null; msgBox = null; scroll = null
        root.removeAllViews()
        root.addView(header("💬 پیام‌رسان SMS", false))
        root.addView(Button(this).apply { text = "＋ گفتگوی جدید"; setOnClickListener { newChat() } })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(8)) }
        val last = LinkedHashMap<String, org.json.JSONObject>()
        val arr = Store.all(this)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i); last.remove(o.getString("k")); last[o.getString("k")] = o
        }
        if (last.isEmpty()) col.addView(TextView(this).apply {
            text = "هنوز گفتگویی ندارید.\n«گفتگوی جدید» را بزنید و شماره را با کد کشور وارد کنید، مثلاً +989121234567"
            setPadding(dp(12), dp(20), dp(12), dp(20)); setTextColor(Color.GRAY)
        })
        for (o in last.values.reversed()) {
            val num = o.getString("n")
            col.addView(bubble(num + "\n" + o.getString("t").take(60), "#FFFFFF") { openChat(num) },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(4), 0, dp(4)) })
        }
        root.addView(ScrollView(this).apply { addView(col) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    private fun newChat() {
        val et = EditText(this).apply { hint = "+989121234567"; inputType = InputType.TYPE_CLASS_PHONE }
        AlertDialog.Builder(this).setTitle("شماره مخاطب").setView(et)
            .setPositiveButton("شروع") { _, _ -> val n = et.text.toString().trim(); if (n.isNotEmpty()) openChat(n) }
            .setNegativeButton("لغو", null).show()
    }

    private fun openChat(num: String) {
        curKey = Store.key(num); curNum = num
        root.removeAllViews()
        root.addView(header(num, true))
        msgBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        scroll = ScrollView(this).apply { addView(msgBox) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val et = EditText(this).apply { hint = "پیام..."; maxLines = 4 }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.WHITE); setPadding(dp(8), dp(4), dp(8), dp(4))
            addView(et, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            micBtn = Button(this@MainActivity).apply { text = "🎤"; setOnClickListener { toggleMic() } }
            addView(micBtn)
            addView(Button(this@MainActivity).apply { text = "ارسال"; setOnClickListener { send(et.text.toString()); et.setText("") } })
        }
        root.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        fillMessages()
    }

    private fun fillMessages() {
        val box = msgBox ?: return
        box.removeAllViews()
        for (o in Store.chat(this, curKey ?: return)) {
            val out = o.getBoolean("o")
            val fp = o.optString("f", "")
            val label = if (fp.isNotEmpty()) "▶ پیام صوتی (" + Vocoder.seconds(fp) + " ثانیه)" else o.getString("t")
            val click: (() -> Unit)? = if (fp.isNotEmpty()) fun() { play(fp) } else null
            box.addView(bubble(label, if (out) "#D9FDD3" else "#FFFFFF", click),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = if (out) Gravity.START else Gravity.END
                    setMargins(0, dp(3), 0, dp(3))
                })
        }
        scroll?.post { scroll?.fullScroll(View.FOCUS_DOWN) }
    }

    @Suppress("DEPRECATION")
    private fun smsMgr(): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) else SmsManager.getDefault()

    private fun toggleMic() {
        if (recording) { recording = false; return }   // توقف ضبط، ارسال خودکار
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askPermissions(); Toast.makeText(this, "اجازه میکروفون را بدهید", Toast.LENGTH_LONG).show(); return
        }
        recording = true
        micBtn?.text = "⏹ ارسال"
        Thread {
            var len = 0
            try {
                val min = AudioRecord.getMinBufferSize(8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 8000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8000))
                try {
                    rec.startRecording()
                    val tmp = ShortArray(800)
                    while (recording && len + 800 <= pcmBuf.size) {
                        val n = rec.read(tmp, 0, tmp.size)
                        if (n <= 0) break
                        System.arraycopy(tmp, 0, pcmBuf, len, n); len += n
                    }
                } finally {
                    try { rec.stop() } catch (e: Exception) { }
                    rec.release()
                }
            } catch (e: Exception) { }
            recording = false
            val pcm = pcmBuf.copyOf(len)
            runOnUiThread { micBtn?.text = "🎤"; sendVoice(pcm) }
        }.start()
    }

    private fun sendVoice(pcm: ShortArray) {
        if (pcm.size < 4000) { Toast.makeText(this, "صدا خیلی کوتاه بود", Toast.LENGTH_SHORT).show(); return }
        val bytes = Vocoder.encode(pcm)
        val chunks = Base64.encodeToString(bytes, Base64.NO_WRAP).chunked(140)
        val num = curNum
        AlertDialog.Builder(this).setTitle("ارسال پیام صوتی")
            .setMessage("این صدا در " + chunks.size + " پیامک ارسال می‌شود و هزینه پیامک حساب می‌شود. ادامه می‌دهید؟")
            .setPositiveButton("ارسال") { _, _ ->
                val id = Integer.toHexString(Random.nextInt(0x10000)).padStart(4, '0')
                val f = File(filesDir, "v_" + id + ".bin"); f.writeBytes(bytes)
                Store.add(this, num, true, "", f.path); fillMessages()
                Toast.makeText(this, "در حال ارسال صدا...", Toast.LENGTH_LONG).show()
                Thread {
                    val sm = smsMgr()
                    for ((i, c) in chunks.withIndex()) {
                        try { sm.sendTextMessage(num, null, "VM" + id + ":" + (i + 1) + "/" + chunks.size + ":" + c, null, null) }
                        catch (e: Exception) { break }
                        Thread.sleep(2000)
                    }
                }.start()
            }.setNegativeButton("لغو", null).show()
    }

    private fun play(path: String) {
        val pcm = try { Vocoder.decode(File(path).readBytes()) } catch (e: Exception) { ShortArray(0) }
        if (pcm.isEmpty()) return
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(8000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        t.write(pcm, 0, pcm.size); t.play()
        Handler(Looper.getMainLooper()).postDelayed({ t.release() }, pcm.size / 8L + 800)
    }

    @Suppress("DEPRECATION")
    private fun send(text: String) {
        if (text.isBlank()) return
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            askPermissions(); Toast.makeText(this, "اجازه ارسال پیامک را بدهید", Toast.LENGTH_LONG).show(); return
        }
        try {
            val sm = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) else SmsManager.getDefault()
            sm.sendMultipartTextMessage(curNum, null, sm.divideMessage(text), null, null)
            Store.add(this, curNum, true, text)
            fillMessages()
        } catch (e: Exception) {
            Toast.makeText(this, "ارسال نشد: " + e.message, Toast.LENGTH_LONG).show()
        }
    }
}
