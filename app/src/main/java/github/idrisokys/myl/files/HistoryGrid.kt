package github.idrisokys.myl.files

import github.idrisokys.myl.Native
import github.idrisokys.myl.common.Icons

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Geçmiş" taraması yalnızca Rust'ta yapılır (`native/src/recent.rs`, `Native.recentFiles`).
 * Burada yalnızca dosya seçici türlerini Rust'un süzebileceği uzantı kümesine çevirme kalır.
 */
internal object RecentFiles {
    /** Dosya seçici türleri için uzantı kümesi (Rust taraması uzantıyla süzer). Tür kısıtı yoksa null. */
    fun allowedExts(mime: List<String>): Set<String>? {
        if (mime.isEmpty()) return null
        val mm = android.webkit.MimeTypeMap.getSingleton()
        return KNOWN_EXTS.filter { e ->
            val t = mm.getMimeTypeFromExtension(e) ?: return@filter false
            mime.any { p -> if (p.endsWith("/*")) t.startsWith(p.dropLast(1)) else t == p }
        }.toSet()
    }

    private val KNOWN_EXTS = listOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg", "tif", "tiff", "ico", "avif",
        "mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "mpg", "mpeg", "wmv", "flv", "ts",
        "mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr", "mid", "midi", "wma",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "csv", "epub",
        "txt", "md", "log", "json", "xml", "html", "htm", "ini", "conf", "cfg", "yml", "yaml", "js", "css", "kt", "java", "py", "sh", "srt", "vcf", "ics",
        "zip", "rar", "7z", "tar", "gz", "apk"
    )
}

/**
 * Geçmiş ızgarasının küçük resimleri. Galerim ile aynı disk önbelleğini (cacheDir/thumbs, aynı etiketler) kullanır:
 * Galerim'de görülen bir resim burada tekrar çözülmez ve tersi.
 */
internal class HistThumbs(ctx: Context) {
    private companion object {
        const val TAG_IMG = 360   // Galerim ile aynı: resim küçük resmi (kısa kenar 360 px)
        const val TAG_VID = 361   // Galerim ile aynı: video karesi
        const val DISK_MAX = 96L * 1024 * 1024
    }

    private val dir = File(ctx.cacheDir, "thumbs")
    private val mem = object : LruCache<String, Bitmap>(maxOf(4096, (Runtime.getRuntime().maxMemory() / 1024 / 16).toInt())) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val puts = AtomicInteger()

    fun cached(f: File): Bitmap? = mem.get(f.path)
    fun clear() = mem.evictAll()
    fun async(r: () -> Unit) { try { pool.execute { r() } } catch (e: Exception) { } }
    fun stop() { try { pool.shutdownNow() } catch (e: Exception) { } }

    fun load(f: File, vid: Boolean): Bitmap? {
        mem.get(f.path)?.let { return it }
        val tag = if (vid) TAG_VID else TAG_IMG
        var b = Native.thumbGet(f, dir, tag)
        if (b == null) {
            b = if (vid) videoFrame(f, 360) else decodeImg(f, 360)
            if (b != null && Native.thumbPut(f, dir, tag, b) && puts.incrementAndGet() % 300 == 0) Native.thumbTrim(dir, DISK_MAX)
        }
        if (b != null) mem.put(f.path, b)
        return b
    }

    /** En küçük kenar >= [minSide] olacak biçimde çözer (küçük resim). */
    private fun decodeImg(f: File, minSide: Int): Bitmap? {
        Native.decodeImage(f.path, minSide, false)?.let { return it }   // Rust; desteklenmeyen biçimde aşağıdaki Android yolu
        return try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            var s = 1
            while (minOf(o.outWidth, o.outHeight) / (s * 2) >= minSide) s *= 2
            val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
            val deg = try {
                when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } catch (e: Exception) { 0 }
            if (deg == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        } catch (e: Throwable) { null }
    }

    private fun videoFrame(f: File, target: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.path)
            val bm = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.getFrameAtTime(0) ?: return null
            val sc = target.toFloat() / minOf(bm.width, bm.height)
            if (sc < 1f) Bitmap.createScaledBitmap(bm, maxOf(1, (bm.width * sc).toInt()), maxOf(1, (bm.height * sc).toInt()), true) else bm
        } catch (e: Throwable) { null } finally { try { r.release() } catch (e: Exception) { } }
    }
}

/**
 * Geçmiş ızgarasındaki kare hücre. Resim/video: küçük resim (videoda oynat işareti). Diğer dosyalar: simge + dosya adı.
 * Seçim (kalem) modunda ya da çoklu seçici açıkken sağ üstte seçim halkası görünür.
 */
internal class HistCell(ctx: Context) : FrameLayout(ctx) {
    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val icon = ImageView(ctx).apply { visibility = View.GONE }
    private val label = TextView(ctx).apply {
        textSize = 11f; setTextColor(0xFFDDDDDD.toInt()); maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE
        gravity = Gravity.CENTER; setPadding(dp(5), 0, dp(5), dp(6)); visibility = View.GONE
    }
    private val badge = ImageView(ctx).apply {
        setImageDrawable(Icons.play()); setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
    }
    private val shade = View(ctx).apply { setBackgroundColor(0x99092C29.toInt()); visibility = View.GONE }
    private val chk = ImageView(ctx).apply { setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE }

    init {
        setBackgroundColor(0x4D2A2A2A)   // %70 şeffaf: dosya arka planı görünür
        addView(img, LayoutParams(-1, -1))
        addView(icon, LayoutParams(dp(48), dp(48), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(20) })
        addView(label, LayoutParams(-1, -2, Gravity.BOTTOM))
        addView(shade, LayoutParams(-1, -1))
        addView(badge, LayoutParams(dp(26), dp(26), Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(5), 0, 0, dp(5)) })
        addView(chk, LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
    }

    /** Küçük resim yüklenene kadar boş kare. */
    fun waiting() { img.setImageDrawable(null); img.visibility = View.VISIBLE; icon.visibility = View.GONE; label.visibility = View.GONE }
    fun showThumb(b: Bitmap) { img.setImageBitmap(b); img.visibility = View.VISIBLE; icon.visibility = View.GONE; label.visibility = View.GONE }
    fun showFile(f: File, doc: Boolean) {
        img.setImageDrawable(null); img.visibility = View.GONE
        icon.setImageDrawable(if (doc) Icons.docBlue() else Icons.file()); icon.visibility = View.VISIBLE
        label.text = f.name; label.visibility = View.VISIBLE
    }
    fun setVideo(v: Boolean) { badge.visibility = if (v) View.VISIBLE else View.GONE }

    fun setSel(mode: Boolean, on: Boolean) {
        shade.visibility = if (mode && on) View.VISIBLE else View.GONE
        chk.visibility = if (mode) View.VISIBLE else View.GONE
        chk.setImageDrawable(if (on) Icons.check() else null)
        chk.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (on) { setColor(0xFF092C29.toInt()); setStroke(dp(2), Color.WHITE) } else { setColor(0x44000000); setStroke(dp(2), 0xCCFFFFFF.toInt()) }
        }
    }

    override fun onMeasure(w: Int, h: Int) { super.onMeasure(w, w) }
}
