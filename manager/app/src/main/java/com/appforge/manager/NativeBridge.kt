package com.appforge.manager

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Everything the web UI can ask the phone to do. Exposed to JS as `NativeBridge`. */
class NativeBridge(private val a: MainActivity) {

    private val ctx: Context = a.applicationContext

    private fun launcherApps(): List<Triple<String, String, android.graphics.drawable.Drawable>> {
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = HashSet<String>()
        return pm.queryIntentActivities(i, 0)
            .filter { it.activityInfo.packageName != ctx.packageName && seen.add(it.activityInfo.packageName) }
            .map { Triple(it.activityInfo.packageName, it.loadLabel(pm).toString(), it.loadIcon(pm)) }
            .sortedBy { it.second.lowercase() }
    }

    private fun iconB64(d: android.graphics.drawable.Drawable): String {
        val bmp = d.toBitmap(72, 72, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ---------- apps ----------
    @JavascriptInterface
    fun getInstalledApps(): String {
        val arr = JSONArray()
        for ((pkg, name, icon) in launcherApps()) {
            arr.put(JSONObject().put("pkg", pkg).put("name", name).put("icon", iconB64(icon)))
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun openApp(pkg: String) {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return
        GuardService.allow(pkg)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        a.runOnUiThread { a.startActivity(i) }
    }

    // ---------- lock ----------
    @JavascriptInterface
    fun lockApp(pkg: String, entry: String) {
        Locks.put(ctx, pkg, entry)
    }

    @JavascriptInterface
    fun unlockApp(pkg: String) {
        Locks.remove(ctx, pkg)
    }

    @JavascriptInterface
    fun biometric() {
        a.runOnUiThread {
            Bio.prompt(a, "AppForge") { ok -> a.js("window.__bio&&window.__bio($ok)") }
        }
    }

    // ---------- permissions ----------
    @JavascriptInterface
    fun permissionsGranted(): Boolean = Settings.canDrawOverlays(ctx) && guardEnabled(ctx)

    @JavascriptInterface
    fun requestPermissions(): Boolean {
        a.runOnUiThread {
            try {
                if (!Settings.canDrawOverlays(ctx)) {
                    a.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                    )
                } else if (!guardEnabled(ctx)) {
                    a.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            } catch (_: Exception) {
            }
        }
        return permissionsGranted()
    }

    // ---------- clean temporary storage ----------
    @JavascriptInterface
    fun startClean() {
        val svc = GuardService.instance
        if (svc == null) {
            a.js("window.__cleanDone&&window.__cleanDone()")
            return
        }
        val list = launcherApps().map { it.first to it.second }
        svc.startClean(
            list,
            { i, n, name -> a.js("window.__cleanProgress&&window.__cleanProgress($i,$n,${JSONObject.quote(name)})") },
            { a.js("window.__cleanDone&&window.__cleanDone()") }
        )
    }

    @JavascriptInterface
    fun stopClean() {
        GuardService.instance?.stopClean()
    }

    // ---------- transfer ----------
    @JavascriptInterface
    fun transferApp(pkg: String, target: String) {
        Thread {
            try {
                val pm = ctx.packageManager
                val ai = pm.getApplicationInfo(pkg, 0)
                val label = pm.getApplicationLabel(ai).toString().replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim()
                    .ifEmpty { pkg }
                val files = mutableListOf(File(ai.sourceDir))
                ai.splitSourceDirs?.forEach { files.add(File(it)) }
                val sub = if (target == "files") "AppForge/MT" else "AppForge"
                val rel = "Download/$sub/$label"
                for (f in files) {
                    val name = if (files.size == 1) "$label.apk" else "$label-${f.name}"
                    val v = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                        put(MediaStore.Downloads.RELATIVE_PATH, rel)
                    }
                    val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                        ?: throw IOException("cannot create file")
                    ctx.contentResolver.openOutputStream(uri)!!.use { out ->
                        f.inputStream().use { it.copyTo(out) }
                    }
                }
                a.runOnUiThread {
                    try {
                        if (target == "files") {
                            ctx.packageManager.getLaunchIntentForPackage("bin.mt.plus")?.let {
                                a.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        } else {
                            val i = Intent(Intent.ACTION_VIEW, Uri.parse("chrome://downloads/"))
                                .setPackage("com.android.chrome").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            a.startActivity(i)
                        }
                    } catch (_: Exception) {
                    }
                }
                a.js("window.__transferDone&&window.__transferDone(true,${JSONObject.quote(rel)})")
            } catch (e: Exception) {
                a.js("window.__transferDone&&window.__transferDone(false,${JSONObject.quote(e.message ?: "error")})")
            }
        }.start()
    }

    // ---------- chrome ----------
    @JavascriptInterface
    fun openChrome(url: String) {
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return
        val base = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        a.runOnUiThread {
            try {
                a.startActivity(Intent(base).setPackage("com.android.chrome"))
            } catch (e: Exception) {
                try { a.startActivity(base) } catch (_: Exception) {}
            }
        }
    }

    @JavascriptInterface
    fun openHtmlInChrome(html: String) {
        try {
            val dir = File(ctx.cacheDir, "preview").apply { mkdirs() }
            val f = File(dir, "index.html")
            f.writeText(html)
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
            val base = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/html")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            a.runOnUiThread {
                try {
                    a.startActivity(Intent(base).setPackage("com.android.chrome"))
                } catch (e: Exception) {
                    try { a.startActivity(base) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        }
    }

    // ---------- download + install the built APK ----------
    fun download(url: String, fileName: String) {
        if (!url.startsWith("https://")) return
        val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "app.apk" }
        val name = if (safe.endsWith(".apk")) safe else "$safe.apk"
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
        File(dir, name).delete()
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, name)
        val id = dm.enqueue(req)
        val rc = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                try { ctx.unregisterReceiver(this) } catch (_: Exception) {}
                install(File(dir, name))
            }
        }
        ContextCompat.registerReceiver(
            ctx, rc, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun install(f: File) {
        if (!f.exists() || f.length() == 0L) return
        a.runOnUiThread {
            try {
                if (!ctx.packageManager.canRequestPackageInstalls()) {
                    a.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    )
                    return@runOnUiThread
                }
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                a.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }
}
