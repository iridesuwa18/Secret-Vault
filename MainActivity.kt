package com.example.vault

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.RippleDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.CancellationSignal
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.text.format.Formatter
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.concurrent.thread

// Palette: vault steel + brass
private val BG = Color.parseColor("#17232C")
private val PLATE = Color.parseColor("#22333F")
private val DEEP = Color.parseColor("#101A21")
private val RIVET = Color.parseColor("#3A5163")
private val BRASS = Color.parseColor("#D4A94F")
private val BONE = Color.parseColor("#ECE6D8")
private val DIM = Color.parseColor("#8FA0AD")
private val SIGNAL = Color.parseColor("#E4604F")

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var root: LinearLayout
    private lateinit var vaultDir: File
    private val base = "/storage/emulated/0"
    private var gen = 0
    private var dialRef: Dial? = null
    private var onBack: (() -> Unit)? = null
    private var full = false
    private var lockShown = false
    private val pinBuf = StringBuilder()
    private var viewToken = 0
    private var vHead: View? = null
    private var vBar: View? = null
    private var vExit: View? = null
    private var mp: MediaPlayer? = null
    private var vSurf: Surface? = null
    private var vTick: Runnable? = null
    private var mctl: MediaController? = null
    private var quickTick: Runnable? = null
    // slideshow state
    private var ssOn = false
    private var ssPaused = false
    private var ssMs = 5000L
    private var ssVideoFull = true
    private var ssTick: Runnable? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        prefs = getSharedPreferences("v", MODE_PRIVATE)
        vaultDir = File(filesDir, "vault").apply { mkdirs() }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(18), dp(28), dp(18), dp(18))
        }
        setContentView(root)
        showLock()
    }

    override fun onStop() { super.onStop(); detachForBackground(); showLock() }

    // If "keep audio playing" is on and a video is playing, let the player outlive the screen:
    // drop its picture, hand it to Bg (kept alive by AudioService), and the vault locks as normal.
    private fun detachForBackground() {
        val p = mp ?: return
        if (!prefs.getBoolean("bg_audio", false)) return
        try {
            if (!p.isPlaying) return
            p.setSurface(null)
            p.setOnPreparedListener(null)
            p.setOnVideoSizeChangedListener(null)
            val c = applicationContext
            p.setOnCompletionListener { Bg.finish(c) }
            p.setOnErrorListener { _, _, _ -> Bg.finish(c); true }
            Bg.mp = p
            mp = null
        } catch (e: Exception) { }
    }

    private fun bgServiceOn() {
        try { startForegroundService(Intent(this, AudioService::class.java)) } catch (e: Exception) { }
    }
    private fun bgServiceOff() { if (Bg.mp == null) stopService(Intent(this, AudioService::class.java)) }

    // Rotation no longer recreates the activity (see manifest configChanges), so the app
    // stays unlocked. Only the lock screen needs a re-layout, keeping any digits typed.
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        if (lockShown) showLock(keepPin = true)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() { val b = onBack; if (b != null) b() else super.onBackPressed() }

    private fun hash(p: String, salt: String): String {
        val k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(p.toCharArray(), salt.toByteArray(), 100000, 256)).encoded
        // NO_WRAP: the old default flag appended a hidden newline to the stored hash
        return android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP)
    }

    // Save a new PIN with a random salt. commit() writes to disk right now, so it can't be lost.
    private fun savePin(p: String) {
        val raw = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val salt = raw.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("s", salt).putString("h", hash(p, salt)).commit()
    }

    // trim() keeps PINs saved by the old version working
    private fun pinOk(p: String): Boolean {
        val salt = prefs.getString("s", null) ?: return false
        val saved = prefs.getString("h", null) ?: return false
        return MessageDigest.isEqual(hash(p, salt).toByteArray(), saved.trim().toByteArray())
    }

    // ---------- Helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(fill: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = r.toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun press(bg: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null)
    private fun lp(w: Int, h: Int, wt: Float = 0f, m: Int = 0) =
        LinearLayout.LayoutParams(w, h, wt).apply { setMargins(m, m, m, m) }

    private fun tv(t: String, size: Float, color: Int = BONE, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        typeface = if (bold) Typeface.create("sans-serif-condensed", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
        setPadding(0, dp(3), 0, dp(3))
    }

    // kind 0 = primary (brass), 1 = secondary (plate), 2 = ghost
    private fun btn(t: String, kind: Int = 1, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 15f; minHeight = 0; minimumHeight = 0
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (kind == 0) BG else if (kind == 1) BONE else BRASS)
        background = press(when (kind) {
            0 -> shape(BRASS, dp(14))
            1 -> shape(PLATE, dp(14), RIVET)
            else -> shape(Color.TRANSPARENT, dp(14))
        })
        setOnClickListener { f() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun rel(f: File) = f.relativeTo(vaultDir).path
    private fun isImg(f: File) = f.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private fun isAud(f: File) = f.extension.lowercase() in listOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "flac", "opus", "amr", "mka")
    private fun isVid(f: File) = f.extension.lowercase() in listOf("mp4", "m4v", "mkv", "webm", "3gp", "mov", "avi")
    // A name that doesn't exist yet: "a.jpg" -> "a (1).jpg"
    private fun fresh(dir: File, name: String): File {
        var t = File(dir, name)
        val n = t.nameWithoutExtension
        val e = if (t.extension.isEmpty()) "" else "." + t.extension
        var i = 1
        while (t.exists()) { t = File(dir, "$n ($i)$e"); i++ }
        return t
    }

    // Number of files and total bytes under f
    private fun stats(f: File): Pair<Int, Long> {
        if (!f.isDirectory) return 1 to f.length()
        var n = 0; var b = 0L
        f.listFiles()?.forEach { val (x, y) = stats(it); n += x; b += y }
        return n to b
    }

    // Copy in chunks so the progress bar moves smoothly, even for one huge video
    private fun copyFile(s: File, t: File, p: Prog?): Boolean {
        return try {
            s.inputStream().use { i ->
                t.outputStream().use { o ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (p?.cancelled == true) { t.delete(); return false }
                        val r = i.read(buf)
                        if (r < 0) break
                        o.write(buf, 0, r)
                        p?.step(s.name, r.toLong(), 0)
                    }
                }
            }
            p?.step(s.name, 0, 1)
            true
        } catch (e: Exception) { t.delete(); false }
    }

    // Move s to d. Folders merge into an existing folder; files that clash get renamed. Nothing is overwritten.
    private fun place(s: File, d: File, p: Prog? = null): Boolean {
        if (p?.cancelled == true) return false
        if (s.isDirectory) {
            if (!d.exists()) {
                val st = if (p != null) stats(s) else null
                if (s.renameTo(d)) { if (st != null) p?.step(d.name, st.second, st.first); return true }
            }
            d.mkdirs()
            var ok = true
            s.listFiles()?.forEach { if (!place(it, File(d, it.name), p)) ok = false }
            if (ok) s.delete()
            return ok
        }
        val t = if (d.exists()) fresh(d.parentFile!!, d.name) else d
        t.parentFile?.mkdirs()
        val sz = s.length()
        if (s.renameTo(t)) { p?.step(t.name, sz, 1); return true }
        if (!copyFile(s, t, p)) return false
        s.delete()
        return true
    }

    // Copy a file or whole folder tree, keeping the folder structure. Never overwrites.
    private fun copyTree(s: File, d: File, done: MutableList<String>, p: Prog? = null): Boolean {
        if (p?.cancelled == true) return false
        if (s.isDirectory) {
            d.mkdirs()
            var ok = true
            s.listFiles()?.forEach { if (!copyTree(it, File(d, it.name), done, p)) ok = false }
            return ok
        }
        val t = fresh(d.parentFile!!, d.name)
        t.parentFile?.mkdirs()
        if (!copyFile(s, t, p)) return false
        done.add(t.path)
        return true
    }

    // Where a vault item goes back to (works for files inside hidden folders too)
    private fun origin(f: File): File {
        var cur: File? = f
        while (cur != null && cur != vaultDir) {
            val o = prefs.getString("o_" + rel(cur), null)
            if (o != null) return File(o, f.relativeTo(cur.parentFile!!).path)
            cur = cur.parentFile
        }
        return File("$base/Restored", f.name)
    }
    private fun clearKeys(f: File) {
        val k = "o_" + rel(f)
        val ed = prefs.edit()
        prefs.all.keys.filter { it == k || it.startsWith("$k/") }.forEach { ed.remove(it) }
        ed.apply()
    }
    private fun rekey(a: String, b: String) {
        val ed = prefs.edit()
        prefs.all.forEach { (k, v) ->
            if (k == "o_$a" || k.startsWith("o_$a/")) ed.remove(k).putString("o_" + b + k.removePrefix("o_$a"), v as String)
        }
        ed.apply()
    }
    private fun sorted(d: File) = d.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()

    private fun show(b: AlertDialog.Builder): AlertDialog {
        val d = b.create()
        d.window?.setBackgroundDrawable(shape(PLATE, dp(22), RIVET))
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(BRASS)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(DIM)
        return d
    }

    private fun ask(title: String, init: String = "", pw: Boolean = false, cb: (String) -> Unit) {
        val e = EditText(this).apply {
            setText(init); setTextColor(BONE); backgroundTintList = ColorStateList.valueOf(BRASS)
            if (pw) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(e) }
        show(AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> if (e.text.isNotBlank()) cb(e.text.toString().trim()) }
            .setNegativeButton("Cancel", null))
    }

    // ---------- Custom views ----------
    // The vault dial: ticks turn as you type, dots show digits entered.
    private inner class Dial : View(this@MainActivity) {
        var count = 0
        var angle = 0f
        var tint = BRASS
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var anim: ValueAnimator? = null

        fun turn(by: Float, ms: Long = 220) {
            anim?.cancel()
            val from = angle
            anim = ValueAnimator.ofFloat(from, from + by).apply {
                duration = ms
                interpolator = DecelerateInterpolator()
                addUpdateListener { angle = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(cx, cy) - dp(14)
            p.style = Paint.Style.FILL; p.color = PLATE; c.drawCircle(cx, cy, r, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(2).toFloat(); p.color = RIVET; c.drawCircle(cx, cy, r, p)

            c.save(); c.rotate(angle, cx, cy)
            p.strokeCap = Paint.Cap.ROUND
            for (i in 0 until 60) {
                val major = i % 5 == 0
                p.color = if (major) tint else RIVET
                p.strokeWidth = dp(if (major) 3 else 2).toFloat()
                val y0 = cy - r + dp(10)
                c.save(); c.rotate(i * 6f, cx, cy)
                c.drawLine(cx, y0, cx, y0 + dp(if (major) 12 else 7), p)
                c.restore()
            }
            c.restore()

            // fixed pointer
            p.style = Paint.Style.FILL; p.color = tint
            val tri = Path().apply {
                moveTo(cx - dp(7), cy - r - dp(13)); lineTo(cx + dp(7), cy - r - dp(13)); lineTo(cx, cy - r - dp(1)); close()
            }
            c.drawPath(tri, p)

            // inner face
            val ri = r * 0.6f
            p.color = DEEP; c.drawCircle(cx, cy, ri, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(2).toFloat(); p.color = RIVET; c.drawCircle(cx, cy, ri, p)
            p.style = Paint.Style.FILL; p.color = tint
            if (count == 0) {
                c.drawCircle(cx, cy - ri * 0.18f, ri * 0.2f, p)
                val stem = Path().apply {
                    moveTo(cx - ri * 0.09f, cy - ri * 0.05f); lineTo(cx + ri * 0.09f, cy - ri * 0.05f)
                    lineTo(cx + ri * 0.17f, cy + ri * 0.48f); lineTo(cx - ri * 0.17f, cy + ri * 0.48f); close()
                }
                c.drawPath(stem, p)
            } else {
                val n = minOf(count, 16)
                val gap = minOf(dp(13).toFloat(), ri * 1.6f / n)
                val x0 = cx - (n - 1) * gap / 2f
                for (i in 0 until n) c.drawCircle(x0 + i * gap, cy, dp(4).toFloat(), p)
            }
        }
    }

    // Image view with pinch zoom, drag to pan, double-tap to zoom in / back out
    private inner class ZoomView : ImageView(this@MainActivity) {
        private val m = Matrix()
        private val v = FloatArray(9)
        private var base = 1f
        var onTap: (() -> Unit)? = null
        private val sd = ScaleGestureDetector(this@MainActivity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoomBy(d.scaleFactor, d.focusX, d.focusY); return true }
        })
        private val gd = GestureDetector(this@MainActivity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (cur() > base * 1.05f) fit() else zoomBy(base * 2.5f / cur(), e.x, e.y)
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                m.postTranslate(-dx, -dy); clamp(); imageMatrix = m; return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        })

        init { scaleType = ScaleType.MATRIX }

        private fun cur(): Float { m.getValues(v); return v[Matrix.MSCALE_X] }

        fun setBitmap(b: Bitmap) { setImageBitmap(b); fit() }

        private fun fit() {
            val d = drawable ?: return
            val dw = d.intrinsicWidth.toFloat(); val dh = d.intrinsicHeight.toFloat()
            if (dw <= 0f || dh <= 0f || width == 0 || height == 0) return
            base = minOf(width / dw, height / dh)
            m.reset(); m.postScale(base, base)
            m.postTranslate((width - dw * base) / 2f, (height - dh * base) / 2f)
            imageMatrix = m
        }

        private fun zoomBy(f: Float, px: Float, py: Float) {
            val c = cur()
            val k = (c * f).coerceIn(base, base * 6f) / c
            m.postScale(k, k, px, py); clamp(); imageMatrix = m
        }

        private fun clamp() {
            val d = drawable ?: return
            val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            m.mapRect(r)
            var dx = 0f; var dy = 0f
            if (r.width() <= width) dx = (width - r.width()) / 2f - r.left
            else if (r.left > 0f) dx = -r.left else if (r.right < width) dx = width - r.right
            if (r.height() <= height) dy = (height - r.height()) / 2f - r.top
            else if (r.top > 0f) dy = -r.top else if (r.bottom < height) dy = height - r.bottom
            m.postTranslate(dx, dy)
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fit() }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            sd.onTouchEvent(e)
            if (!sd.isInProgress) gd.onTouchEvent(e)
            return true
        }
    }

    // Progress window for long jobs: file count, percentage, bytes and an estimated time left.
    // step() may be called from the worker thread.
    private inner class Prog(title: String) {
        @Volatile var cancelled = false
        private var totalFiles = 0
        private var totalBytes = 0L
        private var files = 0
        private var bytes = 0L
        private var t0 = 0L
        private var lastUi = 0L
        private val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(BRASS)
            indeterminateTintList = ColorStateList.valueOf(BRASS)
        }
        private val l1 = tv("Counting files…", 16f, BONE, true)
        private val l2 = tv("", 13f, DIM)
        private val l3 = tv("", 12f, DIM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        private val dlg: AlertDialog

        init {
            val box = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(10), dp(22), 0) }
            box.addView(l1)
            box.addView(bar, lp(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(10) })
            box.addView(l2)
            box.addView(l3, lp(-1, -2).apply { topMargin = dp(4) })
            dlg = show(AlertDialog.Builder(this@MainActivity).setTitle(title).setView(box).setCancelable(false)
                .setNegativeButton("Cancel") { _, _ -> cancelled = true })
        }

        fun begin(f: Int, b: Long) {
            totalFiles = f; totalBytes = b; t0 = SystemClock.elapsedRealtime()
            runOnUiThread { bar.isIndeterminate = false; bar.max = 1000; render("", 0, 0L) }
        }

        fun step(name: String, size: Long, n: Int) {
            files += n; bytes += size
            val now = SystemClock.elapsedRealtime()
            if (now - lastUi < 150) return
            lastUi = now
            val a = files; val b = bytes
            runOnUiThread { render(name, a, b) }
        }

        fun end() { runOnUiThread { try { dlg.dismiss() } catch (e: Exception) { } } }

        private fun left(sec: Double): String =
            if (sec < 60) "${maxOf(1, sec.toInt())} sec" else "${Math.ceil(sec / 60).toInt()} min"

        private fun render(name: String, f: Int, b: Long) {
            val frac = (if (totalBytes > 0) b.toDouble() / totalBytes else if (totalFiles > 0) f.toDouble() / totalFiles else 0.0).coerceIn(0.0, 1.0)
            bar.progress = (frac * 1000).toInt()
            l1.text = "${minOf(f, totalFiles)} of $totalFiles files · ${(frac * 100).toInt()}%"
            val el = (SystemClock.elapsedRealtime() - t0) / 1000.0
            val eta = if (el >= 2 && frac > 0.02) " · about ${left(el * (1 - frac) / frac)} left" else " · estimating time…"
            l2.text = Formatter.formatShortFileSize(this@MainActivity, b) + " of " + Formatter.formatShortFileSize(this@MainActivity, totalBytes) + eta
            l3.text = name
        }
    }

    // Pinch zoom, drag to pan and double-tap zoom for a video. It transforms its one child
    // (a TextureView, which honours scale/translation, unlike VideoView's SurfaceView).
    private inner class ZoomFrame : FrameLayout(this@MainActivity) {
        private var s = 1f
        private var tx = 0f
        private var ty = 0f
        private var vw = 0
        private var vh = 0
        private var cw = 0f
        private var ch = 0f
        var onTap: (() -> Unit)? = null
        private val sd = ScaleGestureDetector(this@MainActivity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoomTo(s * d.scaleFactor, d.focusX, d.focusY); return true }
        })
        private val gd = GestureDetector(this@MainActivity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (s > 1.05f) zoomTo(1f, e.x, e.y) else zoomTo(2.5f, e.x, e.y)
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (s > 1f) { tx -= dx; ty -= dy; applyXform() }
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        })

        fun setVideoSize(w: Int, h: Int) { vw = w; vh = h; post { relayout() } }

        // Size the child to the video's aspect ratio so zoom/pan limits follow the picture, not the black bars
        private fun relayout() {
            val c = getChildAt(0) ?: return
            if (width == 0 || height == 0) return
            if (vw > 0 && vh > 0) {
                val f = minOf(width / vw.toFloat(), height / vh.toFloat())
                cw = vw * f; ch = vh * f
                val l = c.layoutParams
                if (l.width != cw.toInt() || l.height != ch.toInt()) { l.width = cw.toInt(); l.height = ch.toInt(); c.layoutParams = l }
            } else { cw = width.toFloat(); ch = height.toFloat() }
            applyXform()
        }

        private fun zoomTo(target: Float, fx: Float, fy: Float) {
            val ns = target.coerceIn(1f, 6f)
            val k = ns / s
            tx = (fx - width / 2f) * (1 - k) + k * tx
            ty = (fy - height / 2f) * (1 - k) + k * ty
            s = ns
            if (s <= 1.001f) { tx = 0f; ty = 0f }
            applyXform()
        }

        private fun applyXform() {
            val c = getChildAt(0) ?: return
            val mx = maxOf(0f, (cw * s - width) / 2f)
            val my = maxOf(0f, (ch * s - height) / 2f)
            tx = tx.coerceIn(-mx, mx); ty = ty.coerceIn(-my, my)
            c.pivotX = c.width / 2f; c.pivotY = c.height / 2f
            c.scaleX = s; c.scaleY = s; c.translationX = tx; c.translationY = ty
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            s = 1f; tx = 0f; ty = 0f
            post { relayout() }
        }

        // We handle every touch ourselves; taps are reported through onTap
        override fun onInterceptTouchEvent(e: MotionEvent) = true
        override fun onTouchEvent(e: MotionEvent): Boolean {
            sd.onTouchEvent(e)
            if (!sd.isInProgress) gd.onTouchEvent(e)
            return true
        }
    }

    // Small drawn file-type glyphs: 0 folder, 1 image, 2 file
    private inner class Glyph(val kind: Int) : View(this@MainActivity) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            p.strokeJoin = Paint.Join.ROUND; p.strokeWidth = dp(2).toFloat()
            when (kind) {
                0 -> {
                    p.style = Paint.Style.FILL; p.color = BRASS
                    c.drawRoundRect(RectF(0f, h * 0.16f, w * 0.45f, h * 0.5f), w * 0.08f, w * 0.08f, p)
                    c.drawRoundRect(RectF(0f, h * 0.28f, w, h * 0.88f), w * 0.12f, w * 0.12f, p)
                    p.color = Color.parseColor("#B8902F")
                    c.drawRoundRect(RectF(0f, h * 0.46f, w, h * 0.88f), w * 0.12f, w * 0.12f, p)
                }
                1 -> {
                    p.style = Paint.Style.STROKE; p.color = DIM
                    c.drawRoundRect(RectF(dp(1).toFloat(), h * 0.14f, w - dp(1), h * 0.86f), w * 0.12f, w * 0.12f, p)
                    p.style = Paint.Style.FILL
                    p.color = BRASS; c.drawCircle(w * 0.68f, h * 0.38f, w * 0.09f, p)
                    p.color = DIM
                    c.drawPath(Path().apply {
                        moveTo(w * 0.1f, h * 0.8f); lineTo(w * 0.4f, h * 0.5f); lineTo(w * 0.58f, h * 0.7f)
                        lineTo(w * 0.72f, h * 0.58f); lineTo(w * 0.9f, h * 0.8f); close()
                    }, p)
                }
                3 -> {
                    p.style = Paint.Style.STROKE; p.color = DIM
                    c.drawRoundRect(RectF(dp(1).toFloat(), h * 0.14f, w - dp(1), h * 0.86f), w * 0.12f, w * 0.12f, p)
                    p.style = Paint.Style.FILL; p.color = BRASS
                    c.drawPath(Path().apply {
                        moveTo(w * 0.4f, h * 0.33f); lineTo(w * 0.4f, h * 0.67f); lineTo(w * 0.69f, h * 0.5f); close()
                    }, p)
                }
                else -> {
                    p.style = Paint.Style.STROKE; p.color = DIM
                    c.drawPath(Path().apply {
                        moveTo(w * 0.2f, h * 0.1f); lineTo(w * 0.62f, h * 0.1f); lineTo(w * 0.82f, h * 0.3f)
                        lineTo(w * 0.82f, h * 0.9f); lineTo(w * 0.2f, h * 0.9f); close()
                        moveTo(w * 0.62f, h * 0.1f); lineTo(w * 0.62f, h * 0.3f); lineTo(w * 0.82f, h * 0.3f)
                    }, p)
                }
            }
        }
    }

    // ---------- Lock ----------
    private fun unlock() {
        lockShown = false
        val g = gen
        dialRef?.turn(360f, 420)
        root.postDelayed({
            if (g == gen) root.animate().alpha(0f).setDuration(160).withEndAction {
                root.alpha = 1f
                if (g == gen) showVault()
            }
        }, 420)
    }

    private fun showLock(keepPin: Boolean = false) {
        gen++
        leaveViewer()
        lockShown = true
        if (!keepPin) pinBuf.setLength(0)
        root.animate().cancel(); root.alpha = 1f
        root.removeAllViews()
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        root.gravity = Gravity.TOP
        root.setPadding(dp(18), if (land) dp(8) else dp(28), dp(18), if (land) dp(8) else dp(18))
        val first = !prefs.contains("h")
        val hint = if (first) "Choose a PIN, 4 digits or more" else "Enter your PIN"
        val pin = pinBuf

        // Portrait: one centred column. Landscape: dial on the left, keypad on the right.
        // Everything sits in a ScrollView so nothing can ever be cut off on a short screen.
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val right = if (land) LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER } else left
        val wrap = LinearLayout(this).apply {
            orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        wrap.addView(left, if (land) lp(0, -2, 1f) else lp(-1, -2))
        if (land) wrap.addView(right, lp(0, -2, 1f))
        root.addView(ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(wrap, FrameLayout.LayoutParams(-1, -2))
        }, lp(-1, -1))

        left.addView(tv("Secret Folder", 22f, BONE, true).apply { gravity = Gravity.CENTER; letterSpacing = 0.06f })
        val ds = if (land) dp(150) else dp(220)
        val dial = Dial()
        dialRef = dial
        dial.count = pin.length
        left.addView(dial, lp(ds, ds).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        val status = tv(if (pin.isEmpty()) hint else "${pin.length} digits", 14f, DIM).apply { gravity = Gravity.CENTER }
        left.addView(status, lp(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(10) })

        fun fail(msg: String) {
            pin.setLength(0); dial.count = 0; dial.tint = SIGNAL; dial.invalidate()
            status.text = msg; status.setTextColor(SIGNAL)
            dial.performHapticFeedback(HapticFeedbackConstants.REJECT)
            ObjectAnimator.ofFloat(dial, "translationX", 0f, 22f, -22f, 14f, -14f, 0f).setDuration(340).start()
            dial.postDelayed({ dial.tint = BRASS; dial.invalidate(); status.text = if (pin.isEmpty()) hint else "${pin.length} digits"; status.setTextColor(DIM) }, 900)
        }

        fun submit() {
            val p = pin.toString()
            if (first) {
                if (p.length < 4) fail("Min 4 digits") else {
                    savePin(p)
                    unlock()
                }
            } else if (pinOk(p)) unlock()
            else fail("Wrong PIN")
        }

        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"),
            listOf("←", "0", if (first) "Set" else "Open"))
        rows.forEach { r ->
            val line = LinearLayout(this)
            r.forEach { k ->
                val go = k == "Set" || k == "Open"
                val b = btn(k, if (go) 0 else 1) {
                    dial.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (go) submit() else {
                        if (k == "←") { if (pin.isNotEmpty()) { pin.setLength(pin.length - 1); dial.turn(-36f, 160) } }
                        else { pin.append(k); dial.turn(36f, 160) }
                        dial.count = pin.length; dial.invalidate()
                        status.setTextColor(DIM)
                        status.text = if (pin.isEmpty()) hint else "${pin.length} digits"
                    }
                }
                b.textSize = if (k.length > 1) 16f else 22f
                line.addView(b, lp(0, if (land) dp(42) else dp(50), 1f, if (land) dp(3) else dp(5)))
            }
            right.addView(line, lp(-1, -2))
        }
        if (!first) {
            val alt = LinearLayout(this)
            alt.addView(btn("Use fingerprint", 2) { bio() }, lp(0, if (land) dp(40) else dp(46), 1f, dp(2)))
            alt.addView(btn("Forgot PIN?", 2) { resetPin() }, lp(0, if (land) dp(40) else dp(46), 1f, dp(2)))
            right.addView(alt, lp(-1, -2))
        }
    }

    private fun bio() {
        try {
            val ex = mainExecutor
            BiometricPrompt.Builder(this).setTitle("Unlock vault")
                .setNegativeButton("Cancel", ex) { _, _ -> }.build()
                .authenticate(CancellationSignal(), ex, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult?) { unlock() }
                })
        } catch (e: Exception) { toast("Biometrics unavailable") }
    }

    // Forgot PIN: prove it's you with fingerprint or the phone's own lock, then pick a new PIN. Files stay put.
    private fun resetPin() {
        try {
            val ex = mainExecutor
            BiometricPrompt.Builder(this).setTitle("Reset PIN")
                .setSubtitle("Confirm with your fingerprint or phone lock")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build()
                .authenticate(CancellationSignal(), ex, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult?) {
                        prefs.edit().remove("h").remove("s").commit()
                        showLock()
                    }
                    override fun onAuthenticationError(code: Int, msg: CharSequence?) { toast(msg?.toString() ?: "Cancelled") }
                })
        } catch (e: Exception) { toast("Set a phone lock screen first") }
    }

    private fun exportAll(dir: File) {
        if (sorted(dir).isEmpty()) { toast("Nothing to export"); return }
        val out = File("$base/Download/Exported", if (dir == vaultDir) "" else rel(dir))
        val shown = out.path.removePrefix("$base/")
        show(AlertDialog.Builder(this).setTitle("Export everything here?")
            .setMessage("Copies all files into $shown and keeps your folder structure. The vault keeps its own copies.")
            .setPositiveButton("Export") { _, _ ->
                val p = Prog("Exporting")
                thread {
                    val items = sorted(dir)
                    var nf = 0; var nb = 0L
                    items.forEach { val (a, b) = stats(it); nf += a; nb += b }
                    p.begin(nf, nb)
                    val done = ArrayList<String>()
                    var ok = true
                    items.forEach { if (!copyTree(it, File(out, it.name), done, p)) ok = false }
                    if (done.isNotEmpty()) MediaScannerConnection.scanFile(this, done.toTypedArray(), null, null)
                    p.end()
                    runOnUiThread { toast(if (p.cancelled) "Cancelled after ${done.size} files" else if (ok) "Exported ${done.size} files" else "Some files failed") }
                }
            }.setNegativeButton("Cancel", null))
    }

    // Push everything in this folder back to where it came from
    private fun restoreAll(dir: File) {
        val items = sorted(dir)
        if (items.isEmpty()) { toast("Nothing to restore"); return }
        show(AlertDialog.Builder(this).setTitle("Restore everything here?")
            .setMessage("Moves all ${items.size} items in this folder back to where they came from, and takes them out of the vault.")
            .setPositiveButton("Restore") { _, _ ->
                val jobs = items.map { it to origin(it) }
                moveAll(jobs, "Restoring") {
                    jobs.forEach { (f, _) -> if (!f.exists()) { quickRetarget(rel(f), null); clearKeys(f) } }
                    if (dir != vaultDir && dir.list().isNullOrEmpty()) {
                        clearKeys(dir); dir.delete()
                        showVault(dir.parentFile!!)
                    } else showVault(dir)
                }
            }.setNegativeButton("Cancel", null))
    }

    // ---------- Vault view ----------
    private fun rowView(f: File) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = press(shape(PLATE, dp(16)))
        addView(Glyph(if (f.isDirectory) 0 else if (isImg(f)) 1 else if (isVid(f)) 3 else 2), lp(dp(34), dp(34)).apply { rightMargin = dp(14) })
        val t = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        t.addView(tv(f.name, 16f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
        val n = f.list()?.size ?: 0
        t.addView(tv(if (f.isDirectory) (if (n == 1) "1 item" else "$n items") else Formatter.formatShortFileSize(this@MainActivity, f.length()), 12f, DIM))
        addView(t, lp(0, -2, 1f))
    }

    private fun showVault(dir: File = vaultDir, focus: File? = null, focusTop: Int = 0) {
        leaveViewer()
        lockShown = false
        root.setPadding(dp(18), dp(28), dp(18), dp(18))
        root.removeAllViews()
        root.gravity = Gravity.TOP
        val top = dir == vaultDir
        if (!top) onBack = { showVault(dir.parentFile!!) }
        val items = sorted(dir)

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (!top) head.addView(btn("←") { showVault(dir.parentFile!!) }, lp(dp(46), dp(46)).apply { rightMargin = dp(12) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv(if (top) "Secret Folder" else dir.name, 24f, BONE, true))
        titles.addView(tv(if (top) (if (items.size == 1) "1 item hidden" else "${items.size} items hidden") else rel(dir), 13f, DIM).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        })
        head.addView(titles, lp(0, -2, 1f))
        head.addView(btn("Lock", 2) { showLock() }, lp(-2, dp(42)))
        root.addView(head, lp(-1, -2).apply { bottomMargin = dp(12) })

        if (Bg.mp != null) {
            val ban = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = shape(PLATE, dp(14), RIVET)
                setPadding(dp(14), dp(4), dp(6), dp(4))
            }
            ban.addView(tv(if (Bg.queue.isNotEmpty()) "Playing: ${Bg.title}" else "Audio playing in background", 14f, BONE).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, lp(0, -2, 1f))
            if (Bg.queue.isNotEmpty()) ban.addView(btn("Player", 1) { showQuick() }.apply { minWidth = 0; minimumWidth = 0 }, lp(-2, dp(40)).apply { rightMargin = dp(4) })
            ban.addView(btn("Stop", 0) { Bg.finish(applicationContext); showVault(dir) }.apply { minWidth = 0; minimumWidth = 0 }, lp(-2, dp(40)))
            root.addView(ban, lp(-1, -2).apply { bottomMargin = dp(10) })
        }

        val acts = LinearLayout(this)
        acts.addView(btn("Add files", 0) { startBrowse(dir) }.apply { minWidth = 0; minimumWidth = 0 }, lp(0, dp(48), 1.1f, dp(4)))
        acts.addView(btn("New folder", 1) { ask("Folder name") { n -> File(dir, n).mkdirs(); showVault(dir) } }.apply { minWidth = 0; minimumWidth = 0 }, lp(0, dp(48), 1.1f, dp(4)))
        acts.addView(btn("Quick", 1) { showQuick() }.apply { minWidth = 0; minimumWidth = 0 }, lp(0, dp(48), 0.8f, dp(4)))
        root.addView(acts, lp(-1, -2))
        val acts2 = LinearLayout(this)
        acts2.addView(btn("Export all", 1) { exportAll(dir) }, lp(0, dp(44), 1f, dp(4)))
        acts2.addView(btn("Restore all", 1) { restoreAll(dir) }, lp(0, dp(44), 1f, dp(4)))
        if (top) acts2.addView(btn("Change PIN", 1) {
            ask("New PIN, 4 digits or more", "", true) { p ->
                if (p.length < 4) toast("Min 4 digits") else {
                    savePin(p)
                    toast("PIN changed")
                }
            }
        }, lp(0, dp(44), 1f, dp(4)))
        root.addView(acts2, lp(-1, -2).apply { bottomMargin = dp(8) })

        if (items.isEmpty()) {
            root.addView(tv("Nothing in here yet.\nTap Add files to move things in from your phone.", 15f, DIM).apply {
                gravity = Gravity.CENTER; setPadding(dp(24), dp(48), dp(24), 0)
            }, lp(-1, -2))
            return
        }
        val lv = ListView(this).apply {
            divider = null; dividerHeight = dp(8)
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false; setPadding(0, dp(4), 0, dp(8))
        }
        lv.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(i: Int) = items[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, cv: View?, p: ViewGroup?): View = rowView(items[i])
        }
        lv.setOnItemClickListener { _, _, i, _ ->
            val f = items[i]
            if (f.isDirectory) showVault(f)
            else if (isImg(f) || isVid(f)) {
                val m = items.filter { isImg(it) || isVid(it) }
                val t = lv.getChildAt(i - lv.firstVisiblePosition)?.top ?: 0
                viewMedia(m, m.indexOf(f), dir, t)
            } else toast("Long-press for options")
        }
        lv.setOnItemLongClickListener { _, _, i, _ -> options(items[i], dir); true }
        root.addView(lv, lp(-1, 0, 1f))
        if (focus != null) {
            val k = items.indexOf(focus)
            if (k >= 0) lv.post { lv.setSelectionFromTop(k, focusTop) }
        }
    }

    private fun options(f: File, dir: File) {
        show(AlertDialog.Builder(this).setTitle(f.name)
            .setItems(if (!f.isDirectory && (isVid(f) || isAud(f)))
                arrayOf("Restore to original place", "Export copy to Download/Exported", "Rename", "Delete", "Add to Quick folder (audio shortcut)")
            else arrayOf("Restore to original place", "Export copy to Download/Exported", "Rename", "Delete")) { _, w ->
                when (w) {
                    4 -> {
                        val a = rel(f)
                        if (quickLoad().any { it.p == a }) toast("Already in the Quick folder")
                        else ask("Name for this shortcut", f.nameWithoutExtension) { n ->
                            val l = quickLoad(); l.add(QLink(a, n)); quickSave(l)
                            toast("Added to Quick folder")
                        }
                    }
                    0 -> {
                        val t = origin(f)
                        val a = rel(f)
                        clearKeys(f)
                        moveAll(listOf(f to t), "Restoring") {
                            if (!f.exists()) quickRetarget(a, null)
                            toast("Restored to " + (t.parent ?: "").removePrefix("$base/"))
                            showVault(dir)
                        }
                    }
                    1 -> {
                        val p = Prog("Exporting")
                        thread {
                            val out = File("$base/Download/Exported").apply { mkdirs() }
                            val (nf, nb) = stats(f)
                            p.begin(nf, nb)
                            val done = ArrayList<String>()
                            val ok = copyTree(f, File(out, f.name), done, p)
                            if (done.isNotEmpty()) MediaScannerConnection.scanFile(this, done.toTypedArray(), null, null)
                            p.end()
                            runOnUiThread { toast(if (p.cancelled) "Cancelled" else if (ok) "Exported" else "Failed") }
                        }
                    }
                    2 -> ask("New name", f.name) { n ->
                        val d = File(dir, n)
                        if (d.exists()) toast("That name is already taken") else {
                            val a = rel(f); val b = rel(d)
                            if (f.renameTo(d)) { rekey(a, b); quickRetarget(a, b) } else toast("Rename failed")
                        }
                        showVault(dir)
                    }
                    3 -> show(AlertDialog.Builder(this).setTitle("Delete ${f.name} permanently?")
                        .setPositiveButton("Delete") { _, _ ->
                            quickRetarget(rel(f), null)
                            clearKeys(f)
                            thread { f.deleteRecursively(); runOnUiThread { showVault(dir) } }
                        }.setNegativeButton("Cancel", null))
                }
            })
    }

    // ---------- Quick folder: named shortcuts to vault files that play their audio only ----------
    private class QLink(var p: String, var n: String)

    private fun quickLoad(): MutableList<QLink> {
        val out = ArrayList<QLink>()
        try {
            val a = org.json.JSONArray(prefs.getString("q", "[]"))
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(QLink(o.getString("p"), o.getString("n"))) }
        } catch (e: Exception) { }
        return out
    }
    private fun quickSave(l: List<QLink>) {
        val a = org.json.JSONArray()
        l.forEach { a.put(org.json.JSONObject().put("p", it.p).put("n", it.n)) }
        prefs.edit().putString("q", a.toString()).commit()
    }
    // Keep shortcuts pointing at the right file when a vault item is renamed (b = new path) or leaves the vault (b = null)
    private fun quickRetarget(a: String, b: String?) {
        val out = ArrayList<QLink>()
        for (q in quickLoad()) {
            if (q.p == a || q.p.startsWith("$a/")) { if (b != null) { q.p = b + q.p.removePrefix(a); out.add(q) } }
            else out.add(q)
        }
        quickSave(out)
    }

    private fun showQuick() {
        leaveViewer()
        lockShown = false
        root.setPadding(dp(18), dp(28), dp(18), dp(18))
        root.removeAllViews()
        root.gravity = Gravity.TOP
        onBack = { showVault() }
        val links = quickLoad()

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(btn("←") { showVault() }, lp(dp(46), dp(46)).apply { rightMargin = dp(12) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv("Quick folder", 24f, BONE, true))
        titles.addView(tv(if (links.size == 1) "1 shortcut · plays audio only" else "${links.size} shortcuts · plays audio only", 13f, DIM))
        head.addView(titles, lp(0, -2, 1f))
        head.addView(btn("Lock", 2) { showLock() }, lp(-2, dp(42)))
        root.addView(head, lp(-1, -2).apply { bottomMargin = dp(12) })

        // Mini player (shown while something from here is playing)
        val mTitle = tv("", 15f, BONE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val mTime = tv("", 12f, DIM)
        val mBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = ColorStateList.valueOf(BRASS)
        }
        var mPlay: Button? = null
        val mini = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(PLATE, dp(16), RIVET)
            setPadding(dp(14), dp(8), dp(14), dp(10))
            visibility = View.GONE
        }
        var adp: BaseAdapter? = null
        fun updateMini() {
            val p = Bg.mp
            if (p == null || Bg.queue.isEmpty()) { mini.visibility = View.GONE; return }
            mini.visibility = View.VISIBLE
            mTitle.text = Bg.title
            try {
                mPlay?.text = if (p.isPlaying) "Pause" else "Play"
                val d = p.duration; val c = p.currentPosition
                mBar.progress = if (d > 0) (c * 1000L / d).toInt() else 0
                mTime.text = clock(c) + " / " + clock(d)
            } catch (e: Exception) { }
        }
        fun seekBy(ms: Int) {
            try { Bg.mp?.let { it.seekTo((it.currentPosition + ms).coerceIn(0, maxOf(0, it.duration))) } } catch (e: Exception) { }
            updateMini()
        }
        mPlay = btn("Pause", 0) {
            try { Bg.mp?.let { if (it.isPlaying) it.pause() else it.start() } } catch (e: Exception) { }
            updateMini()
        }
        val mRow = LinearLayout(this)
        mRow.addView(btn("−15s") { seekBy(-15000) }, lp(0, dp(44), 1f, dp(3)))
        mRow.addView(mPlay, lp(0, dp(44), 1.3f, dp(3)))
        mRow.addView(btn("+15s") { seekBy(15000) }, lp(0, dp(44), 1f, dp(3)))
        mRow.addView(btn("Stop") { Bg.finish(applicationContext) }, lp(0, dp(44), 1f, dp(3)))
        mini.addView(mTitle)
        mini.addView(mBar, lp(-1, dp(8)).apply { topMargin = dp(4) })
        mini.addView(mTime)
        mini.addView(mRow, lp(-1, -2).apply { topMargin = dp(4) })

        fun playAt(k: Int) {
            val f = File(vaultDir, links[k].p)
            if (!f.exists()) { toast("That file is missing. Remove the shortcut."); return }
            if (Bg.mp != null && Bg.queue.getOrNull(Bg.idx)?.first == f) {
                try { Bg.mp?.let { if (it.isPlaying) it.pause() else it.start() } } catch (e: Exception) { }
                updateMini(); adp?.notifyDataSetChanged(); return
            }
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
            // play from here to the end of the list, skipping missing files
            val q = links.map { File(vaultDir, it.p) to it.n }.filter { it.first.exists() }
            Bg.play(applicationContext, q, q.indexOfFirst { it.first == f })
        }

        if (links.isEmpty()) {
            root.addView(tv("No shortcuts yet.\nLong-press a video or audio file in the vault and choose Add to Quick folder.", 15f, DIM).apply {
                gravity = Gravity.CENTER; setPadding(dp(24), dp(48), dp(24), 0)
            }, lp(-1, 0, 1f))
        } else {
            val lv = ListView(this).apply {
                divider = null; dividerHeight = dp(8)
                selector = ColorDrawable(Color.TRANSPARENT)
                clipToPadding = false; setPadding(0, dp(4), 0, dp(8))
            }
            adp = object : BaseAdapter() {
                override fun getCount() = links.size
                override fun getItem(i: Int) = links[i]
                override fun getItemId(i: Int) = i.toLong()
                override fun getView(i: Int, cv: View?, p: ViewGroup?): View {
                    val q = links[i]
                    val f = File(vaultDir, q.p)
                    val ok = f.exists()
                    val playing = ok && Bg.mp != null && Bg.queue.getOrNull(Bg.idx)?.first == f
                    val row = LinearLayout(this@MainActivity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(14), dp(10), dp(8), dp(10))
                        background = press(shape(PLATE, dp(16), if (playing) BRASS else 0))
                    }
                    row.addView(Glyph(3), lp(dp(34), dp(34)).apply { rightMargin = dp(12) })
                    val t = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                    t.addView(tv(q.n, 16f, if (playing) BRASS else BONE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                    t.addView(tv(if (ok) "↳ " + q.p else "File not found", 12f, DIM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
                    row.addView(t, lp(0, -2, 1f))
                    row.addView(btn("Go to") {
                        if (!ok) toast("That file is missing") else showVault(f.parentFile!!, f, dp(120))
                    }.apply { textSize = 13f; minWidth = 0; minimumWidth = 0; setPadding(dp(10), 0, dp(10), 0) }, lp(-2, dp(38)))
                    row.addView(btn("⋯") {
                        show(AlertDialog.Builder(this@MainActivity).setTitle(q.n)
                            .setItems(arrayOf("Rename shortcut", "Remove from Quick folder")) { _, w ->
                                if (w == 0) ask("Shortcut name", q.n) { n ->
                                    val l = quickLoad(); l.firstOrNull { it.p == q.p }?.n = n; quickSave(l); showQuick()
                                } else {
                                    quickSave(quickLoad().filter { it.p != q.p }); showQuick()
                                }
                            })
                    }.apply { minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0) }, lp(dp(40), dp(38)).apply { leftMargin = dp(6) })
                    row.setOnClickListener { playAt(i) }
                    return row
                }
            }
            lv.adapter = adp
            root.addView(lv, lp(-1, 0, 1f))
        }
        root.addView(mini, lp(-1, -2).apply { topMargin = dp(8) })

        Bg.onChange = { updateMini(); adp?.notifyDataSetChanged() }
        val tick = object : Runnable {
            override fun run() { updateMini(); root.postDelayed(this, 500) }
        }
        quickTick = tick
        root.postDelayed(tick, 500)
        updateMini()
    }

    // ---------- Media viewer (images + videos, prev/next, fullscreen, zoom, slideshow) ----------
    private fun stopMedia() {
        try { mctl?.hide() } catch (e: Exception) { }
        mctl = null
        vTick?.let { root.removeCallbacks(it) }
        vTick = null
        try { mp?.release() } catch (e: Exception) { }
        mp = null
        try { vSurf?.release() } catch (e: Exception) { }
        vSurf = null
        bgServiceOff()
    }

    private fun leaveViewer() {
        viewToken++
        ssOn = false; ssPaused = false; ssCancel(); keepOn(false)
        Bg.onChange = null
        quickTick?.let { root.removeCallbacks(it) }
        quickTick = null
        stopMedia()
        if (full) setFull(false)
        onBack = null
    }

    private fun setFull(on: Boolean) {
        full = on
        val g = if (on) View.GONE else View.VISIBLE
        vHead?.visibility = g; vBar?.visibility = g
        vExit?.visibility = if (on && !ssOn) View.VISIBLE else View.GONE
        root.setBackgroundColor(if (on) Color.BLACK else BG)
        if (on) root.setPadding(0, 0, 0, 0) else root.setPadding(dp(18), dp(28), dp(18), dp(18))
        window.insetsController?.let {
            if (on) {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            } else it.show(WindowInsets.Type.systemBars())
        }
    }

    private fun keepOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun clock(ms: Int): String { val t = maxOf(ms, 0) / 1000; return "%d:%02d".format(t / 60, t % 60) }

    // ---------- Slideshow ----------
    private val ssSteps = intArrayOf(1, 2, 3, 5, 8, 10, 15, 20, 30, 45, 60, 120)

    private fun ssCancel() { ssTick?.let { root.removeCallbacks(it) }; ssTick = null }

    private fun endSlideshow() {
        ssOn = false; ssPaused = false; ssCancel(); keepOn(false); setFull(false)
    }

    // Photos (and videos, if "play to the end" is off) move on after the timer.
    // Videos set to play to the end move on from their completion listener instead.
    private fun ssSchedule(m: List<File>, i: Int, dir: File, top: Int) {
        ssCancel()
        if (!ssOn || ssPaused) return
        val f = m[i]
        if (isVid(f) && ssVideoFull) return
        if (m.size == 1 && isImg(f)) return
        val tk = viewToken
        val r = Runnable { if (ssOn && !ssPaused && tk == viewToken) viewMedia(m, (i + 1) % m.size, dir, top) }
        ssTick = r
        root.postDelayed(r, ssMs)
    }

    private fun slideshowDialog(go: () -> Unit) {
        var k = ssSteps.indexOf(prefs.getInt("ss_sec", 5)).let { if (it < 0) 3 else it }
        val lbl = tv("", 22f, BONE, true).apply { gravity = Gravity.CENTER }
        fun upd() { lbl.text = if (ssSteps[k] == 1) "1 second" else "${ssSteps[k]} seconds" }
        upd()
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(btn("−") { if (k > 0) { k--; upd() } }, lp(dp(60), dp(48)))
        row.addView(lbl, lp(0, -2, 1f))
        row.addView(btn("+") { if (k < ssSteps.size - 1) { k++; upd() } }, lp(dp(60), dp(48)))
        val cb = CheckBox(this).apply {
            text = "Let videos play to the end"
            isChecked = prefs.getBoolean("ss_vid", true)
            setTextColor(BONE); buttonTintList = ColorStateList.valueOf(BRASS)
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        box.addView(tv("Time on each photo", 14f, DIM))
        box.addView(row, lp(-1, -2))
        box.addView(cb, lp(-1, -2).apply { topMargin = dp(10) })
        box.addView(tv("If unticked, videos also switch after the timer.", 12f, DIM))
        show(AlertDialog.Builder(this).setTitle("Slideshow").setView(box)
            .setPositiveButton("Start") { _, _ ->
                ssMs = ssSteps[k] * 1000L
                ssVideoFull = cb.isChecked
                prefs.edit().putInt("ss_sec", ssSteps[k]).putBoolean("ss_vid", ssVideoFull).apply()
                go()
            }.setNegativeButton("Cancel", null))
    }

    private fun viewMedia(m: List<File>, i: Int, dir: File, top: Int) {
        stopMedia()
        ssCancel()
        val f = m[i]
        val token = ++viewToken
        root.removeAllViews()
        root.gravity = Gravity.TOP
        val stopSs = { endSlideshow(); viewMedia(m, i, dir, top) }
        onBack = { if (ssOn) stopSs() else if (full) setFull(false) else showVault(dir, f, top) }
        val goNext = { viewMedia(m, (i + 1) % m.size, dir, top) }
        val goPrev = { viewMedia(m, (i - 1 + m.size) % m.size, dir, top) }

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(btn("←") { showVault(dir, f, top) }, lp(dp(46), dp(46)).apply { rightMargin = dp(12) })
        head.addView(tv(f.name, 16f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, lp(0, -2, 1f))
        head.addView(tv("${i + 1} / ${m.size}", 13f, DIM))
        root.addView(head, lp(-1, -2).apply { bottomMargin = dp(10) })

        val stage = FrameLayout(this).apply { background = shape(DEEP, dp(16)) }
        var tap: () -> Unit = { }

        // Slideshow controls: tap the picture to show them, they hide again after 3 seconds
        if (ssOn) {
            val ctl = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = shape(0xE6101A21.toInt(), dp(18), RIVET)
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            val autoHide = Runnable { if (!ssPaused) ctl.visibility = View.GONE }
            fun reveal() {
                ctl.visibility = View.VISIBLE
                ctl.removeCallbacks(autoHide)
                if (!ssPaused) ctl.postDelayed(autoHide, 3000)
            }
            var pb: Button? = null
            pb = btn(if (ssPaused) "Play" else "Pause") {
                ssPaused = !ssPaused
                pb?.text = if (ssPaused) "Play" else "Pause"
                if (ssPaused) { ssCancel(); try { mp?.pause() } catch (e: Exception) { } }
                else { try { mp?.start() } catch (e: Exception) { }; ssSchedule(m, i, dir, top) }
                reveal()
            }
            ctl.addView(btn("‹") { goPrev() }.apply { textSize = 22f }, lp(dp(52), dp(44), 0f, dp(3)))
            ctl.addView(pb!!, lp(dp(84), dp(44), 0f, dp(3)))
            ctl.addView(btn("›") { goNext() }.apply { textSize = 22f }, lp(dp(52), dp(44), 0f, dp(3)))
            ctl.addView(btn("Stop", 0) { stopSs() }, lp(dp(72), dp(44), 0f, dp(3)))
            tap = { reveal() }
            stage.post { reveal() }
            stage.tag = ctl   // added last so it sits on top
        }

        if (isVid(f)) {
            if (Bg.mp != null) Bg.finish(this)   // never two videos' audio at once
            val zf = ZoomFrame()
            val tex = TextureView(this)
            zf.addView(tex, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            stage.addView(zf, FrameLayout.LayoutParams(-1, -1))

            // The standard Android playback bar (play/pause, slider, time), hidden during a slideshow
            val ctrl = MediaController(this)
            mctl = ctrl
            ctrl.setMediaPlayer(object : MediaController.MediaPlayerControl {
                override fun start() { try { mp?.start() } catch (e: Exception) { } }
                override fun pause() { try { mp?.pause() } catch (e: Exception) { } }
                override fun getDuration(): Int = try { mp?.duration ?: 0 } catch (e: Exception) { 0 }
                override fun getCurrentPosition(): Int = try { mp?.currentPosition ?: 0 } catch (e: Exception) { 0 }
                override fun seekTo(pos: Int) { try { mp?.seekTo(pos) } catch (e: Exception) { } }
                override fun isPlaying(): Boolean = try { mp?.isPlaying == true } catch (e: Exception) { false }
                override fun getBufferPercentage(): Int = 100
                override fun canPause() = true
                override fun canSeekBackward() = true
                override fun canSeekForward() = true
                override fun getAudioSessionId(): Int = try { mp?.audioSessionId ?: 0 } catch (e: Exception) { 0 }
            })
            ctrl.setAnchorView(zf)
            zf.onTap = {
                if (ssOn) tap() else if (ctrl.isShowing) ctrl.hide() else ctrl.show(3000)
            }

            // Loop toggle (top left): filled brass when on. Remembered between videos; ignored during a slideshow.
            var lb: Button? = null
            fun paintLoop() {
                val on = prefs.getBoolean("loop_vid", false)
                lb?.setTextColor(if (on) BG else BONE)
                lb?.background = press(if (on) shape(BRASS, dp(14)) else shape(PLATE, dp(14), RIVET))
            }
            lb = btn("Loop") {
                val on = !prefs.getBoolean("loop_vid", false)
                prefs.edit().putBoolean("loop_vid", on).apply()
                try { mp?.isLooping = on && !ssOn } catch (e: Exception) { }
                paintLoop()
            }
            paintLoop()
            if (!ssOn) stage.addView(lb!!, FrameLayout.LayoutParams(dp(64), dp(40), Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(12), 0, 0) })

            tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    if (token != viewToken) return
                    val p = MediaPlayer()
                    mp = p
                    try {
                        p.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                        val sf = Surface(st)
                        vSurf = sf
                        p.setSurface(sf)
                        p.setDataSource(f.path)
                        p.isLooping = !ssOn && prefs.getBoolean("loop_vid", false)
                        p.setOnVideoSizeChangedListener { _, vw, vh -> zf.setVideoSize(vw, vh) }
                        p.setOnPreparedListener { pl ->
                            if (token == viewToken) {
                                zf.setVideoSize(pl.videoWidth, pl.videoHeight)
                                if (!(ssOn && ssPaused)) {
                                    pl.start()
                                    if (prefs.getBoolean("bg_audio", false)) bgServiceOn()
                                }
                                if (!ssOn) zf.post { ctrl.show(3000) }
                            }
                        }
                        p.setOnCompletionListener {
                            if (token == viewToken) {
                                if (ssOn && !ssPaused && ssVideoFull) goNext() else bgServiceOff()
                            }
                        }
                        p.setOnErrorListener { _, _, _ ->
                            toast("Can't play this video")
                            if (ssOn) root.postDelayed({ if (ssOn && token == viewToken) goNext() }, 1500)
                            true
                        }
                        p.prepareAsync()
                    } catch (e: Exception) { toast("Can't play this video") }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) { }
            }
        } else {
            val iv = ZoomView()
            iv.onTap = { if (ssOn) tap() }
            stage.addView(iv, FrameLayout.LayoutParams(-1, -1))
            thread {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, o)
                var sm = 1
                while (o.outWidth / sm > 2048 || o.outHeight / sm > 2048) sm *= 2
                val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sm })
                runOnUiThread { if (token == viewToken && bmp != null) iv.setBitmap(bmp) }
            }
        }
        (stage.tag as? View)?.let {
            stage.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(16) })
        }
        val exit = btn("Exit fullscreen", 1) { setFull(false) }.apply { visibility = View.GONE }
        stage.addView(exit, FrameLayout.LayoutParams(-2, dp(40), Gravity.TOP or Gravity.END).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) })
        root.addView(stage, lp(-1, 0, 1f))
        if (ssOn) { stage.alpha = 0f; stage.animate().alpha(1f).setDuration(300).start() }

        val bar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (isVid(f)) {
            val bg = CheckBox(this).apply {
                text = "Keep audio playing when I leave the app"
                textSize = 13f
                isChecked = prefs.getBoolean("bg_audio", false)
                setTextColor(BONE); buttonTintList = ColorStateList.valueOf(BRASS)
                setOnCheckedChangeListener { _, on ->
                    prefs.edit().putBoolean("bg_audio", on).apply()
                    if (on) {
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
                        val playing = try { mp?.isPlaying == true } catch (e: Exception) { false }
                        if (playing) bgServiceOn()
                    } else bgServiceOff()
                }
            }
            bar.addView(bg, lp(-1, -2).apply { bottomMargin = dp(4) })
        }
        val btns = LinearLayout(this)
        bar.addView(btns, lp(-1, -2))
        btns.addView(btn("‹") { goPrev() }.apply { textSize = 22f }, lp(0, dp(52), 0.6f, dp(4)))
        btns.addView(btn("Slideshow") {
            slideshowDialog {
                ssOn = true; ssPaused = false; keepOn(true)
                setFull(true)
                viewMedia(m, i, dir, top)
            }
        }, lp(0, dp(52), 1.3f, dp(4)))
        if (isVid(f)) btns.addView(btn("Fullscreen", 0) { setFull(true) }, lp(0, dp(52), 1.3f, dp(4)))
        btns.addView(btn("›") { goNext() }.apply { textSize = 22f }, lp(0, dp(52), 0.6f, dp(4)))
        root.addView(bar, lp(-1, -2).apply { topMargin = dp(8) })
        vHead = head; vBar = bar; vExit = exit
        if (full) setFull(true)   // slideshow keeps the new screen fullscreen
        ssSchedule(m, i, dir, top)
    }

    // ---------- Device browser ----------
    private fun startBrowse(dest: File) {
        if (!Environment.isExternalStorageManager()) {
            toast("Allow 'All files access', then reopen the app")
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        pickSel.clear()
        browse(File(base), dest)
    }

    // Ticked items (full paths). Kept while you move between folders so you can pick from several places.
    private val pickSel = HashSet<String>()

    private fun browse(dir: File, dest: File) {
        leaveViewer()
        val atBase = dir.path == base
        val leave = { if (atBase) { pickSel.clear(); showVault(dest) } else browse(dir.parentFile!!, dest) }
        onBack = leave
        root.removeAllViews()
        root.gravity = Gravity.TOP
        val entries = sorted(dir)
        val tint = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(BRASS, DIM))

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(btn("←") { leave() }, lp(dp(46), dp(46)).apply { rightMargin = dp(12) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv("Pick what to hide", 20f, BONE, true))
        titles.addView(tv(dir.path, 12f, DIM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.START })
        head.addView(titles, lp(0, -2, 1f))
        root.addView(head, lp(-1, -2).apply { bottomMargin = dp(10) })

        val lv = ListView(this)
        lv.divider = null; lv.dividerHeight = dp(6)
        lv.selector = ColorDrawable(Color.TRANSPARENT)

        var hideBtn: Button? = null
        var allBtn: Button? = null
        fun refresh() {
            val n = pickSel.size
            hideBtn?.text = if (n == 0) "Hide ticked" else "Hide $n ticked"
            allBtn?.text = if (entries.isNotEmpty() && entries.all { pickSel.contains(it.path) }) "Clear all" else "Select all"
        }

        lv.adapter = object : BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(i: Int) = entries[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, cv: View?, p: ViewGroup?): View {
                val f = entries[i]
                val row = LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(4), dp(14), dp(4))
                    background = shape(PLATE, dp(14))
                }
                // The box only ticks. Tapping anywhere else on the row opens a folder.
                val cb = CheckBox(this@MainActivity).apply {
                    isFocusable = false
                    buttonTintList = tint
                    isChecked = pickSel.contains(f.path)
                    setOnClickListener {
                        if (isChecked) pickSel.add(f.path) else pickSel.remove(f.path)
                        refresh()
                    }
                }
                row.addView(cb, lp(dp(52), dp(48)))
                row.addView(Glyph(if (f.isDirectory) 0 else if (isImg(f)) 1 else if (isVid(f)) 3 else 2), lp(dp(30), dp(30)).apply { rightMargin = dp(12) })
                val t = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                t.addView(tv(f.name, 15f, if (f.isDirectory) BRASS else BONE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
                t.addView(tv(if (f.isDirectory) "Folder" else Formatter.formatShortFileSize(this@MainActivity, f.length()), 12f, DIM))
                row.addView(t, lp(0, -2, 1f))
                if (f.isDirectory) row.addView(tv("›", 22f, DIM))
                // The row handles its own tap: folders open, files tick
                row.setOnClickListener {
                    if (f.isDirectory) browse(f, dest)
                    else {
                        if (!pickSel.add(f.path)) pickSel.remove(f.path)
                        cb.isChecked = pickSel.contains(f.path)
                        refresh()
                    }
                }
                return row
            }
        }
        val r1 = LinearLayout(this)
        hideBtn = btn("Hide ticked", 0) {
            val picked = pickSel.map { File(it) }.filter { it.exists() }
            // if a folder and something inside it are both ticked, only the folder is moved
            val tops = picked.filter { f -> picked.none { o -> o != f && f.path.startsWith(o.path + "/") } }
            if (tops.isEmpty()) toast("Tick some files or folders first") else { pickSel.clear(); hideItems(tops, dest) }
        }
        r1.addView(hideBtn, lp(0, dp(48), 1.5f, dp(4)))
        r1.addView(btn("Cancel", 1) { pickSel.clear(); showVault(dest) }, lp(0, dp(48), 1f, dp(4)))
        root.addView(r1, lp(-1, -2))
        val r2 = LinearLayout(this)
        allBtn = btn("Select all", 1) {
            val allOn = entries.isNotEmpty() && entries.all { pickSel.contains(it.path) }
            entries.forEach { if (allOn) pickSel.remove(it.path) else pickSel.add(it.path) }
            lv.invalidateViews(); refresh()
        }
        r2.addView(allBtn, lp(0, dp(48), 1f, dp(4)))
        if (!atBase) r2.addView(btn("Hide this folder", 1) { pickSel.clear(); hideItems(listOf(dir), dest) }, lp(0, dp(48), 1f, dp(4)))
        root.addView(r2, lp(-1, -2))
        if (entries.isEmpty()) root.addView(tv("This folder is empty.", 15f, DIM).apply { gravity = Gravity.CENTER; setPadding(0, dp(40), 0, 0) }, lp(-1, -2))
        else root.addView(lv, lp(-1, 0, 1f).apply { topMargin = dp(8) })
        refresh()
    }

    private fun hideItems(srcs: List<File>, dest: File) {
        val ed = prefs.edit()
        val jobs = srcs.map { f ->
            // folders merge into a same-named vault folder; files that clash are renamed
            val d = if (f.isDirectory) File(dest, f.name) else fresh(dest, f.name)
            if (!prefs.contains("o_" + rel(d))) ed.putString("o_" + rel(d), f.parent)
            f to d
        }
        ed.apply()
        moveAll(jobs, "Hiding") { showVault(dest) }
    }

    private fun moveAll(jobs: List<Pair<File, File>>, title: String = "Moving", after: () -> Unit) {
        val p = Prog(title)
        thread {
            var nf = 0; var nb = 0L
            jobs.forEach { val (a, b) = stats(it.first); nf += a; nb += b }
            p.begin(nf, nb)
            var ok = true
            for ((f, d) in jobs) {
                if (p.cancelled) break
                try { if (!place(f, d, p)) ok = false } catch (e: Exception) { ok = false }
            }
            val paths = jobs.flatMap { listOf(it.first.path, it.second.path) }.filter { it.startsWith(base) }
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
            p.end()
            runOnUiThread { toast(if (p.cancelled) "Cancelled" else if (ok) "Done" else "Some items failed"); after() }
        }
    }
}

// Holds the player that outlives the screen: a video's sound after you leave the app,
// or the Quick folder's audio queue.
private object Bg {
    var mp: MediaPlayer? = null
    var queue: List<Pair<File, String>> = emptyList()   // file + the name you gave the shortcut
    var idx = 0
    var onChange: (() -> Unit)? = null
    val title: String get() = queue.getOrNull(idx)?.second ?: ""

    fun release() {
        try { mp?.release() } catch (e: Exception) { }
        mp = null; queue = emptyList(); idx = 0
        onChange?.invoke()
    }
    fun finish(c: Context) { release(); c.stopService(Intent(c, AudioService::class.java)) }

    // Audio only: no surface is ever attached, so a video file plays just its sound
    fun play(c: Context, q: List<Pair<File, String>>, i: Int) {
        try { mp?.release() } catch (e: Exception) { }
        mp = null
        if (i < 0 || i >= q.size) { finish(c); return }
        queue = q; idx = i
        val p = MediaPlayer()
        try {
            p.setWakeMode(c, PowerManager.PARTIAL_WAKE_LOCK)
            p.setDataSource(q[i].first.path)
            p.setOnPreparedListener { it.start(); onChange?.invoke() }
            p.setOnCompletionListener { next(c) }
            p.setOnErrorListener { _, _, _ -> next(c); true }
            mp = p
            p.prepareAsync()
        } catch (e: Exception) {
            try { p.release() } catch (x: Exception) { }
            mp = null
            next(c)
            return
        }
        try { c.startForegroundService(Intent(c, AudioService::class.java)) } catch (e: Exception) { }
        onChange?.invoke()
    }
    fun next(c: Context) { if (idx + 1 < queue.size) play(c, queue, idx + 1) else finish(c) }
}

// Foreground service whose only job is to keep the process (and the audio) alive in the background.
// The notification is deliberately generic: no file name, hidden on the lock screen.
class AudioService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == "stop") { Bg.release(); stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bg", "Background audio", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, AudioService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "bg")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Audio playing")
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stop).build())
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        return START_NOT_STICKY
    }

    override fun onDestroy() { super.onDestroy() }
}
