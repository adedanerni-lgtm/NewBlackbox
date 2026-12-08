package top.niunaijun.blackboxa.util

import android.app.Activity
import android.app.PendingIntent
import android.app.ProgressDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.input.input
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject

/**
 * Tombol "Perbarui aplikasi": memeriksa rilis "latest" di GitHub, mengunduh APK-nya,
 * lalu memasangnya lewat PackageInstaller (menimpa aplikasi yang sudah terpasang).
 *
 * Repo privat: masukkan token GitHub (fine-grained, Contents: Read-only) saat diminta.
 */
object UpdateManager {
    private const val TAG = "UpdateManager"
    private const val REPO = "adedanerni-lgtm/NewBlackbox"
    private const val PREFS = "update_prefs"
    private const val KEY_TOKEN = "github_token"
    private const val ACTION_INSTALL_RESULT = "top.niunaijun.blackboxa.UPDATE_INSTALL_RESULT"

    private var receiverRegistered = false

    private class ReleaseInfo(
            val publishedAtMillis: Long,
            val assetId: Long,
            val assetName: String,
            val assetSize: Long
    )

    private class HttpError(val code: Int) : Exception("HTTP $code")

    // ---------------------------------------------------------------- publik

    fun checkForUpdate(activity: Activity) {
        toast(activity, "Memeriksa pembaruan...")
        Thread {
            try {
                val release = fetchRelease(activity)
                activity.runOnUiThread { showUpdateDialog(activity, release) }
            } catch (e: HttpError) {
                activity.runOnUiThread { onHttpError(activity, e.code) }
            } catch (e: Throwable) {
                Log.e(TAG, "Cek pembaruan gagal: ${e.message}", e)
                toast(activity, "Gagal memeriksa pembaruan: ${e.javaClass.simpleName} ${e.message}")
            }
        }.start()
    }

    // ---------------------------------------------------------------- jaringan

    private fun token(context: Context): String? =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)

    private fun open(
            url: String,
            context: Context,
            accept: String,
            withAuth: Boolean
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", accept)
        conn.setRequestProperty("User-Agent", "BlackBox-Updater")
        if (withAuth) {
            val t = token(context)
            if (!t.isNullOrEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $t")
            }
        }
        return conn
    }

    private fun fetchRelease(context: Context): ReleaseInfo {
        val conn =
                open(
                        "https://api.github.com/repos/$REPO/releases/tags/latest",
                        context,
                        "application/vnd.github+json",
                        true
                )
        try {
            val code = conn.responseCode
            if (code != 200) throw HttpError(code)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            val published = fmt.parse(json.getString("published_at"))?.time ?: 0L
            val assets = json.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.getString("name")
                if (name.endsWith(".apk")) {
                    return ReleaseInfo(published, a.getLong("id"), name, a.getLong("size"))
                }
            }
            throw IllegalStateException("Rilis tidak berisi file APK")
        } finally {
            conn.disconnect()
        }
    }

    private fun download(
            context: Context,
            release: ReleaseInfo,
            target: File,
            onProgress: (Int) -> Unit
    ) {
        var url = "https://api.github.com/repos/$REPO/releases/assets/${release.assetId}"
        var withAuth = true
        var redirects = 0
        while (true) {
            val conn = open(url, context, "application/octet-stream", withAuth)
            try {
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location =
                            conn.getHeaderField("Location")
                                    ?: throw IllegalStateException("Redirect tanpa Location")
                    // Alamat tujuan (penyimpanan GitHub) tidak boleh menerima header Authorization
                    url = location
                    withAuth = false
                    redirects++
                    if (redirects > 5) throw IllegalStateException("Terlalu banyak redirect")
                    continue
                }
                if (code != 200) throw HttpError(code)
                val declared = conn.contentLengthLong
                val total = if (declared > 0) declared else release.assetSize
                conn.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        var last = -1
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            done += n
                            val pct =
                                    if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100)
                                    else 0
                            if (pct != last) {
                                last = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    // ---------------------------------------------------------------- dialog

    private fun showUpdateDialog(activity: Activity, release: ReleaseInfo) {
        val installedAt =
                try {
                    activity.packageManager.getPackageInfo(activity.packageName, 0).lastUpdateTime
                } catch (e: Throwable) {
                    0L
                }
        val newer = release.publishedAtMillis > installedAt
        val df = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
        val sizeMb = release.assetSize / (1024 * 1024)
        val text =
                (if (newer) "Ada versi yang lebih baru." else "Kamu sudah memakai versi terbaru.") +
                        "\n\nDibuat: ${df.format(Date(release.publishedAtMillis))}" +
                        "\nUkuran: $sizeMb MB"
        MaterialDialog(activity).show {
            title(text = "Perbarui aplikasi")
            message(text = text)
            positiveButton(text = if (newer) "Unduh & pasang" else "Pasang ulang") {
                startDownload(activity, release)
            }
            negativeButton(text = "Tutup")
        }
    }

    private fun onHttpError(activity: Activity, code: Int) {
        val hasToken = !token(activity).isNullOrEmpty()
        val msg =
                when (code) {
                    404, 401 ->
                        if (hasToken)
                            "Rilis tidak ditemukan atau token tidak punya akses (kode $code)."
                        else
                            "Rilis tidak ditemukan (kode $code). Kalau repo ini privat, masukkan token GitHub (hanya-baca) supaya bisa mengunduh. Kalau belum ada build yang selesai, tunggu build di GitHub Actions selesai dulu."
                    403 -> "Akses ditolak atau batas permintaan GitHub tercapai (kode 403). Coba lagi nanti."
                    else -> "GitHub membalas dengan kode $code."
                }
        MaterialDialog(activity).show {
            title(text = "Pembaruan gagal")
            message(text = msg)
            positiveButton(text = "Masukkan token") { askToken(activity) }
            negativeButton(text = "Tutup")
        }
    }

    private fun askToken(activity: Activity) {
        MaterialDialog(activity).show {
            title(text = "Token GitHub")
            message(
                    text =
                            "Buat token fine-grained di GitHub dengan izin 'Contents: Read-only' untuk repo NewBlackbox, lalu tempel di sini."
            )
            input(hint = "github_pat_...") { _, text ->
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_TOKEN, text.toString().trim())
                        .apply()
                checkForUpdate(activity)
            }
            positiveButton(text = "Simpan")
            negativeButton(text = "Batal")
        }
    }

    // ---------------------------------------------------------------- unduh & pasang

    private fun startDownload(activity: Activity, release: ReleaseInfo) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            toast(
                    activity,
                    "Izinkan 'Pasang aplikasi tidak dikenal' untuk BlackBox, lalu kembali dan tekan Perbarui lagi."
            )
            try {
                activity.startActivity(
                        Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}")
                        )
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Gagal membuka pengaturan izin pasang: ${e.message}")
            }
            return
        }

        @Suppress("DEPRECATION")
        val progress =
                ProgressDialog(activity).apply {
                    setTitle("Mengunduh pembaruan")
                    setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
                    max = 100
                    setCancelable(false)
                    show()
                }

        Thread {
            try {
                val file = File(activity.cacheDir, "update.apk")
                if (file.exists()) file.delete()
                download(activity, release, file) { pct ->
                    activity.runOnUiThread { progress.progress = pct }
                }
                activity.runOnUiThread { progress.dismiss() }
                install(activity, file)
            } catch (e: Throwable) {
                Log.e(TAG, "Unduh/pasang gagal: ${e.message}", e)
                activity.runOnUiThread { progress.dismiss() }
                toast(activity, "Gagal: ${e.javaClass.simpleName} ${e.message}")
            }
        }.start()
    }

    private fun install(activity: Activity, apk: File) {
        ensureReceiver(activity)
        val installer = activity.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            apk.inputStream().use { input ->
                session.openWrite("update.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(ACTION_INSTALL_RESULT).setPackage(activity.packageName)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(activity, sessionId, intent, flags)
            session.commit(pending.intentSender)
            toast(activity, "Menyiapkan pemasangan...")
        } catch (e: Throwable) {
            session.abandon()
            throw e
        } finally {
            session.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun confirmIntent(intent: Intent): Intent? =
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }

    private fun ensureReceiver(context: Context) {
        if (receiverRegistered) return
        val app = context.applicationContext
        val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        val status =
                                intent.getIntExtra(
                                        PackageInstaller.EXTRA_STATUS,
                                        PackageInstaller.STATUS_FAILURE
                                )
                        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        when (status) {
                            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                                val confirm = confirmIntent(intent)
                                if (confirm != null) {
                                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    app.startActivity(confirm)
                                }
                            }
                            PackageInstaller.STATUS_SUCCESS ->
                                    Toast.makeText(app, "Pembaruan terpasang", Toast.LENGTH_LONG)
                                            .show()
                            else -> {
                                val hint =
                                        if (message != null &&
                                                        (message.contains("INCOMPATIBLE") ||
                                                                message.contains("signature"))
                                        )
                                                "\nTanda tangan berbeda dengan versi yang terpasang. Hapus aplikasi lama satu kali, lalu pasang versi baru."
                                        else ""
                                Toast.makeText(
                                                app,
                                                "Gagal memasang (kode $status): $message$hint",
                                                Toast.LENGTH_LONG
                                        )
                                        .show()
                            }
                        }
                    }
                }
        val filter = IntentFilter(ACTION_INSTALL_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        receiverRegistered = true
    }

    private fun toast(activity: Activity, text: String) {
        activity.runOnUiThread { Toast.makeText(activity, text, Toast.LENGTH_LONG).show() }
    }
}
