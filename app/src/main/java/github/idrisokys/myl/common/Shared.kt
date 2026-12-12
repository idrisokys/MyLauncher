package github.idrisokys.myl.common

import github.idrisokys.myl.L

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.EditText
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.widget.Toast
import java.io.File

/** Dosyalarım ve Galerim için ortak depolama izni (MyL'nin Notlarım/Link klasörü izniyle aynı: tüm dosyalara erişim). */
object StoragePerm {
    fun has(a: Activity): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else a.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** İzin yoksa sistemin izin ekranını açar. */
    fun request(a: Activity) {
        if (Build.VERSION.SDK_INT >= 30) a.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${a.packageName}")))
        else a.requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
    }
}

/** Görünmez / yön değiştiren / biçim denetim karakterleri (Rust `proto::is_spoof_char` ile AYNI küme): DEL+C1, U+00AD, U+061C, U+180E, U+200B-200F, U+202A-202E, U+2060-206F, U+FEFF, U+FFF9-FFFB. */
private const val SPOOF = "\u007f-\u009f\u00ad\u061c\u180e\u200b-\u200f\u202a-\u202e\u2060-\u206f\ufeff\ufff9-\ufffb"

/** Karşıdan gelen cihaz adı gibi ekranda gösterilecek metinden kontrol/bidi/görünmez karakterleri `_` yapar (boşsa "?"). */
fun cleanLabel(raw: String): String =
    raw.replace(Regex("[\\u0000-\\u001f$SPOOF]"), "_").trim().ifEmpty { "?" }

/**
 * Karşıdan gelen dosya adını temizler (Rust `proto::clean_name` ile aynı kurallar): yol parçaları atılır, kontrol/bidi/görünmez
 * karakterler ve `: * ? " < > |` → `_`, baştaki noktalar atılır; en çok [maxChars] karakter VE [maxBytes] UTF-8 bayt
 * (dosya sistemi sınırı 255 bayt; `.rastgele.part` ve `_1` eki için pay bırakılır). Karakterler ortadan bölünmez.
 */
fun cleanFileName(raw: String, maxChars: Int = 120, maxBytes: Int = 200): String {
    val n = raw.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[\\u0000-\\u001f:*?\"<>|$SPOOF]"), "_").trimStart('.')
    val sb = StringBuilder(); var chars = 0; var bytes = 0; var i = 0
    while (i < n.length) {
        val cp = n.codePointAt(i)
        val b = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
        if (chars + 1 > maxChars || bytes + b > maxBytes) break
        sb.appendCodePoint(cp); chars++; bytes += b; i += Character.charCount(cp)
    }
    return sb.toString().ifBlank { "file" }
}

/** [name] adı klasörde varsa ad_1, ad_2… diye çakışmayan bir dosya yolu döndürür. */
fun uniqueFile(d: File, name: String): File {
    var t = File(d, name); var n = 1
    // ".bashrc" gibi baştaki noktalı adlar uzantısız sayılır (".bashrc" → ".bashrc_1", "_1.bashrc" değil)
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    while (t.exists()) { t = File(d, "${base}_$n$ext"); n++ }
    return t
}

/** Yolu çözümler (sembolik bağlar dahil); olmazsa mutlak yola düşer. */
private fun canon(f: File): String = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }

private fun onemsizDir() = File(Environment.getExternalStorageDirectory(), ".onemsiz")

/**
 * [f], ana dizindeki ".onemsiz" klasörünün KENDİSİ ya da onu İÇEREN bir klasör (ör. depolama kökü) mü?
 * Böyle bir öğe .onemsiz'e taşınamaz: hedef kendi alt klasörü olur ve kopyalama kendi içine sonsuza dek devam ederdi.
 */
fun isOnemsizRootOrParent(f: File): Boolean {
    val d = canon(onemsizDir()); val c = canon(f)
    return c == d || d.startsWith(if (c.endsWith(File.separator)) c else c + File.separator)
}

/** [f] tam olarak ana dizindeki ".onemsiz" klasörünün kendisi mi? */
fun isOnemsizRoot(f: File): Boolean = canon(f) == canon(onemsizDir())

/**
 * Silmek yerine dosyayı ana dizindeki gizli ".onemsiz" klasörüne taşır (aynı ad varsa ad_1, ad_2…).
 * Klasörde .nomedia olduğundan taşınan resimler hiçbir galeride görünmez; Galerim de gizli klasörleri taramaz.
 * .onemsiz'in kendisi ya da onu içeren bir klasör verilirse false döner (bkz. [isOnemsizRootOrParent]).
 */
fun moveToOnemsiz(f: File): Boolean = try {
    if (isOnemsizRootOrParent(f)) false else {
    val d = onemsizDir()
    d.mkdirs()
    try { File(d, ".nomedia").createNewFile() } catch (e: Exception) { }
    val t = uniqueFile(d, f.name)
    if (f.renameTo(t)) true
    else if (f.isDirectory) {
        // Aynı bölümde değilse klasör içeriğiyle kopyalanır, başarılıysa kaynak silinir
        if (f.copyRecursively(t, overwrite = false)) { f.deleteRecursively(); true } else { t.deleteRecursively(); false }
    } else {
        val lm = f.lastModified()
        try {
            f.copyTo(t, overwrite = false)
        } catch (e: FileAlreadyExistsException) {
            throw e                       // hedef başkasına ait (yarış): silme
        } catch (e: Exception) {
            t.delete()                    // yarım kalan kopyayı temizle
            throw e
        }
        t.setLastModified(lm)
        if (f.delete()) true else { t.delete(); false }
    }
    }
} catch (e: Exception) { false }

/** Dosya zaten ana dizindeki .onemsiz klasörünün içinde mi? (Orada "Sil" kalıcı siler; yoksa sonsuz taşıma olurdu.) */
fun isInOnemsiz(f: File): Boolean =
    f.absolutePath.startsWith(File(Environment.getExternalStorageDirectory(), ".onemsiz").absolutePath + File.separator)

/**
 * Dosya sağlayıcının / dışarıdan gelen adreslerin açabileceği yerler: paylaşılan depolama ve önbellekteki
 * view / myl_share / images klasörleri. Uygulamanın özel veri klasörü (/data/data/...) KAPSAM DIŞIDIR.
 */
fun isPublicPath(c: Context, f: File): Boolean {
    val p = canon(f)
    val roots = listOf(
        Environment.getExternalStorageDirectory(),
        File(c.cacheDir, "view"), File(c.cacheDir, "myl_share"), File(c.cacheDir, "images")
    )
    return roots.any { val r = canon(it); p == r || p.startsWith(r + File.separator) }
}

/**
 * Başka bir uygulamadan (Paylaş menüsü / VIEW) gelen adres kabul edilebilir mi?
 * - content://: kabul (kendi sağlayıcılarımız yolu zaten [isPublicPath] ile sınırlıyor).
 * - file://: yalnızca kendi ürettiğimiz cacheDir/myl_share dosyaları; başka her yol reddedilir
 *   (uygulamanın özel verisi dahil herhangi bir dosyayı okutmaya çalışan uygulamalara karşı).
 */
fun isAcceptableIncomingUri(c: Context, u: Uri): Boolean = when (u.scheme?.lowercase()) {
    "content" -> true
    "file" -> u.path?.let { File(it) }?.let { canon(it).startsWith(canon(File(c.cacheDir, "myl_share")) + File.separator) } ?: false
    else -> false
}

/** Tek satırlık metin girişi diyaloğu. */
fun Activity.promptText(title: String, init: String, ok: (String) -> Unit) {
    val e = EditText(this).apply { setText(init); setSingleLine() }
    AlertDialog.Builder(this).setTitle(title).setView(e).setPositiveButton(L("Tamam", "OK")) { _, _ -> ok(e.text.toString().trim()) }.setNegativeButton(L("İptal", "Cancel"), null).show()
}

/**
 * Tüm bildirimler (eski Toast yerine): yazı yok, sadece simge. Tamamlanan işlemde YEŞİL onay, hata/sorunda KIRMIZI çarpı.
 * Simge ana ekrandaki simgelerle aynı boyutta (56dp); ekranın altında, açık olan bölümün (Activity) üstünde belirir
 * ve kendiliğinden kaybolur. Devam eden işlem mesajları ("Taşınıyor…") simge göstermez.
 * Sistem Toast'ının arka planı değiştirilemediği için (Android 11+) kendi katmanımızı çiziyoruz.
 */
object Notice {
    private val handler = Handler(Looper.getMainLooper())
    private var shown: View? = null
    private var remove: Runnable? = null

    private fun activityOf(c: Context): Activity? {
        var x: Context? = c
        while (x is ContextWrapper) { if (x is Activity) return x; x = x.baseContext }
        return null
    }

    /** Mesaj süresi (ms). */
    fun duration(long: Boolean) = if (long) 3500L else 2000L

    /** [error]: true = kırmızı çarpı, false = yeşil onay, null = eski kelime sezgisi (dosya adı içeren mesajlarda açıkça verin). */
    fun show(c: Context, msg: CharSequence, long: Boolean = false, error: Boolean? = null) {
        val t = msg.toString().trimEnd()
        if (t.endsWith("…") || t.endsWith("...")) return   // sürüyor: sonunda yeşil/kırmızı simge çıkacak
        val a = activityOf(c)
        val host = a?.takeIf { !it.isFinishing && !it.isDestroyed }?.findViewById<ViewGroup>(android.R.id.content)
        if (host == null) { // ekran yoksa son çare sistem Toast'ı
            Toast.makeText(c.applicationContext, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show(); return
        }
        val act: Activity = a!!
        val d = c.resources.displayMetrics.density
        clear()
        val tv = NoticeIcon(act, !(error ?: isError(msg.toString()))).apply {
            contentDescription = msg      // ekranda görünmez, erişilebilirlik için
            isClickable = false; isFocusable = false
            translationZ = 100f * d
        }
        host.addView(tv, FrameLayout.LayoutParams((56 * d).toInt(), (56 * d).toInt(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (96 * d).toInt() })
        tv.bringToFront()
        shown = tv
        val r = Runnable { tv.animate().alpha(0f).setDuration(250).withEndAction { (tv.parent as? ViewGroup)?.removeView(tv); if (shown === tv) shown = null }.start() }
        remove = r
        handler.postDelayed(r, duration(long))
    }

    /** Mesaj bir hata / sorun / uyarı mı? (kırmızı) Değilse işlem tamamlanmıştır (yeşil). */
    private fun isError(msg: String): Boolean {
        val m = msg.lowercase(java.util.Locale("tr", "TR"))
        val m2 = msg.lowercase(java.util.Locale.ROOT)   // İngilizce metinde "I" → "ı" olmasın
        val bad = listOf(
            "emedi", "amadı", "emiyor", "amıyor", "emez", "amaz",          // -lamadı, -lemedi, -lanamaz ...
            "bulunamad", "yok", "zaten", "izni", "izin ", "geçersiz", "hata", "başarısız",
            "bekleyin", "girin", "seç", "içeremez", "gerekli",
            "could not", "cannot", "can't", "not found", "no device", "nothing", "failed", "error", "too small", "invalid", "select", "first", "wait",
            "already", "required", "permission", "no number", "no app", "not enough", "not support", "no saved", "no open", "no results", "at most", "grant", "allow this"
        )
        return bad.any { m.contains(it) || m2.contains(it) }
    }

    private fun clear() {
        remove?.let { handler.removeCallbacks(it) }
        shown?.let { (it.parent as? ViewGroup)?.removeView(it) }
        shown = null; remove = null
    }

    /** Başsız (arayüzsüz) bölümler için: mesajı gösterip süre dolunca activity'yi kapatır. */
    fun showThenFinish(a: Activity, msg: CharSequence, long: Boolean = false, error: Boolean? = null) {
        show(a, msg, long, error)
        Handler(Looper.getMainLooper()).postDelayed({ if (!a.isFinishing) a.finish() }, duration(long) + 150)
    }
}


/** Bildirim simgesi: yeşil daire içinde beyaz onay işareti ya da kırmızı daire içinde beyaz çarpı. */
class NoticeIcon(ctx: Context, private val ok: Boolean) : View(ctx) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (ok) 0xFF5AB316.toInt() else 0xFFEE1010.toInt() }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = minOf(w, h) / 2f
        c.drawCircle(w / 2f, h / 2f, r, fill)
        stroke.strokeWidth = r * 0.26f
        if (ok) {
            val p = Path()
            p.moveTo(w * 0.28f, h * 0.52f); p.lineTo(w * 0.43f, h * 0.66f); p.lineTo(w * 0.73f, h * 0.35f)
            c.drawPath(p, stroke)
        } else {
            c.drawLine(w * 0.34f, h * 0.34f, w * 0.66f, h * 0.66f, stroke)
            c.drawLine(w * 0.66f, h * 0.34f, w * 0.34f, h * 0.66f, stroke)
        }
    }
}
