package com.example.vault

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.hardware.biometrics.BiometricPrompt
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import java.io.File
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var root: LinearLayout
    private lateinit var vaultDir: File
    private val base = "/storage/emulated/0"

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        prefs = getSharedPreferences("v", MODE_PRIVATE)
        vaultDir = File(filesDir, "vault").apply { mkdirs() }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 100, 40, 40) }
        setContentView(root)
        showLock()
    }

    override fun onStop() { super.onStop(); showLock() }

    private fun hash(p: String, salt: String): String {
        val k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(p.toCharArray(), salt.toByteArray(), 100000, 256)).encoded
        return android.util.Base64.encodeToString(k, 0)
    }

    private fun tv(t: String, size: Float) = TextView(this).apply { text = t; textSize = size; setPadding(0, 12, 0, 12) }
    private fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun rel(f: File) = f.relativeTo(vaultDir).path
    private fun isImg(f: File) = f.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private fun uniq(dir: File, name: String): File {
        var d = File(dir, name)
        if (d.exists()) d = File(dir, name + "_" + System.currentTimeMillis())
        return d
    }
    private fun sorted(d: File) = d.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()

    private fun ask(title: String, init: String = "", cb: (String) -> Unit) {
        val e = EditText(this).apply { setText(init) }
        AlertDialog.Builder(this).setTitle(title).setView(e)
            .setPositiveButton("OK") { _, _ -> if (e.text.isNotBlank()) cb(e.text.toString().trim()) }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- Lock ----------
    private fun showLock() {
        root.removeAllViews()
        val first = !prefs.contains("h")
        root.addView(tv(if (first) "Create a PIN" else "Vault locked", 24f))
        val pin = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN (min 4 digits)"
        }
        root.addView(pin)
        root.addView(btn(if (first) "Save PIN" else "Unlock") {
            val p = pin.text.toString()
            if (first) {
                if (p.length < 4) toast("Min 4 digits") else {
                    val s = System.nanoTime().toString()
                    prefs.edit().putString("s", s).putString("h", hash(p, s)).apply()
                    showVault()
                }
            } else if (hash(p, prefs.getString("s", "")!!) == prefs.getString("h", "")) showVault()
            else toast("Wrong PIN")
        })
        if (!first) root.addView(btn("Use fingerprint") { bio() })
    }

    private fun bio() {
        try {
            val ex = mainExecutor
            BiometricPrompt.Builder(this).setTitle("Unlock vault")
                .setNegativeButton("Cancel", ex) { _, _ -> }.build()
                .authenticate(CancellationSignal(), ex, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult?) { showVault() }
                })
        } catch (e: Exception) { toast("Biometrics unavailable") }
    }

    // ---------- Vault view ----------
    private fun showVault(dir: File = vaultDir) {
        root.removeAllViews()
        val top = dir == vaultDir
        root.addView(tv(if (top) "Secret Folder" else rel(dir), if (top) 24f else 16f))
        root.addView(btn("+ Add files/folders here") { startBrowse(dir) })
        root.addView(btn("New folder") { ask("Folder name") { n -> File(dir, n).mkdirs(); showVault(dir) } })
        if (!top) root.addView(btn("⬆ Up") { showVault(dir.parentFile!!) })
        val items = sorted(dir)
        val lv = ListView(this)
        lv.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1,
            items.map { (if (it.isDirectory) "📁 " else "📄 ") + it.name })
        lv.setOnItemClickListener { _, _, i, _ ->
            val f = items[i]
            if (f.isDirectory) showVault(f) else if (isImg(f)) viewImage(f, dir) else toast("Long-press for options")
        }
        lv.setOnItemLongClickListener { _, _, i, _ -> options(items[i], dir); true }
        root.addView(lv)
    }

    private fun options(f: File, dir: File) {
        AlertDialog.Builder(this).setTitle(f.name)
            .setItems(arrayOf("Restore to original place", "Export copy to Download/Exported", "Rename", "Delete")) { _, w ->
                when (w) {
                    0 -> {
                        val parent = File(prefs.getString("o_" + rel(f), "$base/Restored")!!)
                        prefs.edit().remove("o_" + rel(f)).apply()
                        moveAll(listOf(f to uniq(parent, f.name))) { showVault(dir) }
                    }
                    1 -> thread {
                        val out = File("$base/Download/Exported").apply { mkdirs() }
                        val d = uniq(out, f.name)
                        val ok = try { f.copyRecursively(d, true) } catch (e: Exception) { false }
                        MediaScannerConnection.scanFile(this, arrayOf(d.path), null, null)
                        runOnUiThread { toast(if (ok) "Exported" else "Failed") }
                    }
                    2 -> ask("New name", f.name) { n ->
                        val d = File(dir, n)
                        val old = prefs.getString("o_" + rel(f), null)
                        if (f.renameTo(d)) {
                            if (old != null) prefs.edit().remove("o_" + rel(f)).putString("o_" + rel(d), old).apply()
                        } else toast("Rename failed")
                        showVault(dir)
                    }
                    3 -> AlertDialog.Builder(this).setTitle("Delete ${f.name} permanently?")
                        .setPositiveButton("Delete") { _, _ ->
                            thread { f.deleteRecursively(); runOnUiThread { showVault(dir) } }
                        }.setNegativeButton("Cancel", null).show()
                }
            }.show()
    }

    private fun viewImage(f: File, back: File) {
        root.removeAllViews()
        root.addView(btn("⬅ Back") { showVault(back) })
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (o.outWidth / s > 2048 || o.outHeight / s > 2048) s *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
        root.addView(ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        })
    }

    // ---------- Device browser ----------
    private fun startBrowse(dest: File) {
        if (!Environment.isExternalStorageManager()) {
            toast("Allow 'All files access', then reopen the app")
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        browse(File(base), dest)
    }

    private fun browse(dir: File, dest: File) {
        root.removeAllViews()
        val atBase = dir.path == base
        val entries = ArrayList<File>()
        val labels = ArrayList<String>()
        if (!atBase) { entries.add(dir.parentFile!!); labels.add("⬆  ..") }
        sorted(dir).forEach { entries.add(it); labels.add((if (it.isDirectory) "📁 " else "") + it.name) }
        val lv = ListView(this)
        lv.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        lv.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, labels)
        lv.setOnItemClickListener { _, _, i, _ -> if (entries[i].isDirectory) browse(entries[i], dest) }
        root.addView(tv(dir.path, 13f))
        root.addView(btn("Hide ticked files") {
            val sel = lv.checkedItemPositions
            val srcs = entries.indices.filter { sel[it] && !entries[it].isDirectory }.map { entries[it] }
            if (srcs.isEmpty()) toast("Tick some files first") else hideItems(srcs, dest)
        })
        if (!atBase) root.addView(btn("Hide THIS folder") { hideItems(listOf(dir), dest) })
        root.addView(btn("Cancel") { showVault(dest) })
        root.addView(lv)
    }

    private fun hideItems(srcs: List<File>, dest: File) {
        val ed = prefs.edit()
        val jobs = srcs.map { s ->
            val d = uniq(dest, s.name)
            ed.putString("o_" + rel(d), s.parent)
            s to d
        }
        ed.apply()
        moveAll(jobs) { showVault(dest) }
    }

    private fun moveAll(jobs: List<Pair<File, File>>, after: () -> Unit) {
        toast("Moving, please wait…")
        thread {
            var ok = true
            for ((s, d) in jobs) {
                try {
                    d.parentFile?.mkdirs()
                    if (!s.renameTo(d)) {
                        if (s.copyRecursively(d, true)) s.deleteRecursively() else { d.deleteRecursively(); ok = false }
                    }
                } catch (e: Exception) { ok = false }
            }
            val paths = jobs.flatMap { listOf(it.first.path, it.second.path) }.filter { it.startsWith(base) }
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
            runOnUiThread { toast(if (ok) "Done" else "Some items failed"); after() }
        }
    }
}
