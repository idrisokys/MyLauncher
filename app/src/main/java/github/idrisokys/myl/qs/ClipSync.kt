package github.idrisokys.myl.qs

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Pano eşitleme: Hızlı Paylaş AÇIKKEN bu telefonda kopyalanan metin/link ağdaki açık cihazlara (`POST /c`) gider;
 * cihazlardan gelen metin telefonun panosuna yazılır (alma tarafı: Rust `Event::Clip` → [apply], Kotlin sunucusunda `/c`).
 *
 * Android 10+ kısıtı: arka plandaki uygulama panoyu OKUYAMAZ (yazabilir). Bu yüzden gönderme üç yoldan olur:
 *  1. Uygulama/başlatıcı ön plandaysa dinleyici doğrudan okur.
 *  2. Okuma engelliyse şeffaf [ClipGrabActivity] açılıp odak alınır (arka plandan etkinlik başlatma izni gerekir:
 *     "Diğer uygulamaların üzerinde göster" → `adb shell appops set github.idrisokys.myl SYSTEM_ALERT_WINDOW allow`).
 *  3. Başlatıcı ana ekrana dönünce ([pushFromFocused]) pano okunur; son gönderilenden farklıysa gönderilir.
 *
 * Döngü önleme: dışarıdan gelen metin yazılınca [last] ve kısa bir [ignoreUntil] penceresi kaydedilir.
 * Gizli panolar (parola yöneticisi: IS_SENSITIVE) gönderilmez. Metin 1 MiB'i aşarsa gönderilmez.
 */
object ClipSync {
    private const val MAX = 1 shl 20
    private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"          // API 33 ClipDescription.EXTRA_IS_SENSITIVE
    private const val REMOTE = "android.content.extra.IS_REMOTE_DEVICE"          // API 33 ClipDescription.EXTRA_IS_REMOTE_DEVICE

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "qs-clip").apply { isDaemon = true } }
    @Volatile private var last: String? = null
    @Volatile private var ignoreUntil = 0L
    @Volatile private var gen = 0
    @Volatile private var lastGrab = 0L
    @Volatile private var lastTs = 0L          // en son okunan pano içeriğinin zaman damgası
    private var cm: ClipboardManager? = null
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("qs_cfg", 0)
    /** Varsayılan AÇIK (Hızlı Paylaş açıkken). Kapatmak için `qs_cfg` içinde `clip` = false. */
    fun enabled(c: Context) = prefs(c).getBoolean("clip", true)
    fun setEnabled(c: Context, on: Boolean) { prefs(c).edit().putBoolean("clip", on).apply() }

    // ------------------------------------------------------------ aç / kapat (ReceiverService ile)

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            if (listener != null) return@post
            val m = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm = m
            last = try { read(app, m) } catch (e: Exception) { null }       // mevcut pano gönderilmez
            val l = ClipboardManager.OnPrimaryClipChangedListener { onChanged(app) }
            listener = l
            try { m.addPrimaryClipChangedListener(l) } catch (e: Exception) { listener = null }
        }
    }

    fun stop() {
        main.post {
            listener?.let { try { cm?.removePrimaryClipChangedListener(it) } catch (e: Exception) { } }
            listener = null
            gen++
        }
    }

    // ------------------------------------------------------------ yerel kopya → cihazlara

    private fun onChanged(app: Context) {
        if (!enabled(app) || SystemClock.elapsedRealtime() < ignoreUntil) return
        val m = cm ?: return
        val t = try { read(app, m) } catch (e: Exception) { null }
        if (t != null) lastTs = try { m.primaryClipDescription?.timestamp ?: 0L } catch (e: Exception) { 0L }
        when {
            t == null && blocked(m) -> grab(app)        // arka plan: okuma engelli → odak almayı dene
            !t.isNullOrEmpty() -> push(app, t)
        }
    }

    /** Başlatıcı/etkinlik odaktayken (okuma serbest) panoyu okuyup gerekirse gönderir. */
    fun pushFromFocused(a: Activity) {
        val app = a.applicationContext
        if (!ReceiverService.enabled(app) || !enabled(app)) return
        val m = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        // Açıklama okumak uyarı göstermez; içerik okumak (Android 12+) "panodan yapıştırıldı" uyarısı gösterir.
        // Bu yüzden pano değişmediyse içerik hiç okunmaz.
        val ts = try { m.primaryClipDescription?.timestamp ?: 0L } catch (e: Exception) { 0L }
        if (ts != 0L && ts == lastTs) return
        val t = try { read(app, m) } catch (e: Exception) { null }
        lastTs = ts
        if (!t.isNullOrEmpty()) push(app, t)
    }

    /** Pano var, metin türünde, ama okunamıyor → arka plan kısıtı. */
    private fun blocked(m: ClipboardManager): Boolean = try {
        val d = m.primaryClipDescription
        m.hasPrimaryClip() && d != null && (d.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || d.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)) && m.primaryClip == null
    } catch (e: Exception) { false }

    /** Şeffaf etkinlikle odak alıp panoyu okutur. Arka plandan başlatma engellenirse sessizce vazgeçilir. */
    private fun grab(app: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastGrab < 800) return
        lastGrab = now
        try {
            app.startActivity(Intent(app, ClipGrabActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        } catch (e: Exception) { }
    }

    /** Panodaki düz metni döner; metin değilse, boşsa, gizliyse ya da okunamıyorsa null. */
    private fun read(app: Context, m: ClipboardManager): String? {
        val clip = m.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val d = clip.description
        if (d.extras?.getBoolean(SENSITIVE, false) == true) return null
        if (!d.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) && !d.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
            && !d.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST)) return null
        val item = clip.getItemAt(0)
        val s = item.text?.toString()
            ?: item.uri?.takeIf { u -> u.scheme == "http" || u.scheme == "https" }?.toString()
        return s?.takeIf { x -> x.isNotEmpty() }
    }

    private fun push(app: Context, text: String) {
        if (text == last || text.toByteArray(Charsets.UTF_8).size > MAX) return
        last = text
        val g = ++gen
        val peers = Peers.list()
        if (peers.isEmpty()) return
        io.execute {
            for (p in peers) {
                if (g != gen) return@execute                    // daha yeni bir kopya var
                if (!post(p, text)) {
                    // Bayat adres/port olabilir: yeniden çözüp bir kez daha dene
                    val np = reresolve(app, p)
                    if (np != null && (np.port != p.port || np.host != p.host)) { Peers.put(np.svc, np); post(np, text) }
                }
            }
        }
    }

    /** `POST /c`: karşı cihaz 200 dönerse true (eski sürümler 500 döner). */
    private fun post(p: Peer, text: String): Boolean = try {
        val body = text.toByteArray(Charsets.UTF_8)
        Socket().use { s ->
            s.tcpNoDelay = true; s.soTimeout = 8000
            s.connect(InetSocketAddress(p.host, p.port), 5000)
            val o = s.outputStream
            o.write(("POST /c HTTP/1.1\r\nHost: qs\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
            o.write(body); o.flush()
            val line = s.getInputStream().bufferedReader().readLine()
            line?.contains(" 200") == true
        }
    } catch (e: Exception) { false }

    // ------------------------------------------------------------ cihazdan gelen metin → pano

    /** Rust olayı / Kotlin sunucusu çağırır (herhangi bir iş parçacığı). */
    fun apply(ctx: Context, text: String) {
        val app = ctx.applicationContext
        if (text.isEmpty() || !enabled(app)) return
        main.post {
            val m = cm ?: (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            last = text
            ignoreUntil = SystemClock.elapsedRealtime() + 1500      // kendi yazdığımız değişiklik gönderilmesin
            val clip = ClipData.newPlainText("Hızlı Paylaş", text)
            if (Build.VERSION.SDK_INT >= 33) {
                // Android 13+: "başka cihazdan" işareti; sistem kopyalama önizlemesinde içeriği göstermez
                clip.description.extras = PersistableBundle().apply { putBoolean(REMOTE, true) }
            }
            try { m.setPrimaryClip(clip) } catch (e: Exception) { }
        }
    }
}
