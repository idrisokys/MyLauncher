package github.idrisokys.myl.gallery

import github.idrisokys.myl.L

import github.idrisokys.myl.common.*

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import github.idrisokys.myl.Native
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.content.Context
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.viewpager.widget.PagerAdapter
import androidx.viewpager.widget.ViewPager
import java.io.File
import java.util.concurrent.Executors
import org.fossify.editor.activities.EditActivity

/**
 * Galerim: telefondaki tüm resim ve videoları tek ızgarada gösterir.
 * - Kalem simgesi: seçim modu (bu modda basılı tutup silme duraklatılır)
 * - Seçim modunda: tümünü seç, klasöre taşı, çöp (seçilenleri .onemsiz klasörüne taşı)
 */
open class GalleryActivity : Activity() {
    private val bg = 0xFF121212.toInt(); private val bar = 0xFF092C29.toInt(); private val accent = 0xFF4FA3F0.toInt()
    private lateinit var titleV: TextView
    private lateinit var selAllV: ImageView; private lateinit var moveV: ImageView; private lateinit var trashV: ImageView; private lateinit var penV: ImageView
    private lateinit var okV: View
    private var pickReq = false; private var pickMulti = false; private var pickType = ""; private var pickMax = Int.MAX_VALUE
    private lateinit var gv: GridView; private lateinit var emptyV: TextView
    private var gridAd: BaseAdapter? = null
    private val root: File = Environment.getExternalStorageDirectory()
    private val prefs by lazy { getSharedPreferences("gallery", 0) }
    private val IMG = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg")
    private val VID = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v")
    private var media = listOf<File>()          // tüm resim + video, en yeni başta
    private var loaded = false; private var scanning = false; private var lastScan = 0L
    private var selMode = false
    private val sel = linkedSetOf<File>()
    private var asked = false
    private var viewer: Viewer? = null
    private val EDITABLE = setOf("jpg", "jpeg", "png", "webp")   // sihirli değnekle düzenlenebilen türler
    private val REQ_EDIT = 4711
    private var editing: File? = null

    companion object {
        /** Dosyalarım'dan bir resme dokunulunca: bu dosya doğrudan tam ekran gezginde açılır. */
        const val EXTRA_FILE = "github.idrisokys.myl.gallery.FILE"
        /** Disk önbelleği etiketleri (360 px kısa kenar): resim küçük resmi / video karesi. */
        private const val TAG_IMG = 360
        private const val TAG_VID = 361
        /** Disk önbelleğinin üst sınırı; aşılınca en eski girdiler silinir. */
        private const val THUMB_CACHE_MAX = 96L * 1024 * 1024
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun tv(t: String, s: Float, c: Int) = TextView(this).apply { text = t; textSize = s; setTextColor(c) }
    private fun toast(m: String) = Notice.show(this, m, false)
    private fun uri(f: File) = KFileProvider.uriFor(this, f)

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        Thread { Native.thumbTrim(thumbDir, THUMB_CACHE_MAX) }.apply { isDaemon = true }.start()   // eski küçük resimleri buda
        window.statusBarColor = Color.BLACK; window.navigationBarColor = bar
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg) }
        val tb = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(bar); setPadding(dp(12), 0, dp(6), 0) }
        titleV = tv(L("Galerim", "My Gallery"), 21f, Color.WHITE).apply { typeface = Fonts.bold(context); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        fun ib(ic: Drawable, desc: String, vis: Int, click: () -> Unit) = ImageView(this).apply {
            setImageDrawable(ic); setColorFilter(Color.WHITE); contentDescription = desc
            setPadding(dp(9), dp(9), dp(9), dp(9)); visibility = vis; setOnClickListener { click() }
        }
        selAllV = ib(Icons.selectAll(), L("Tümünü seç", "Select all"), View.GONE) { selectAll() }
        moveV = ib(Icons.move(), L("Klasöre taşı", "Move to folder"), View.GONE) { moveSelected() }
        trashV = ib(Icons.delete(), L("Seçilenleri .onemsiz klasörüne taşı", "Move selected to .onemsiz"), View.GONE) { deleteSelected() }   // kalemin hemen solunda
        penV = ib(Icons.rename(), L("Seç", "Select"), View.VISIBLE) { setSelMode(!selMode) }
        tb.addView(titleV, LinearLayout.LayoutParams(0, -2, 1f))
        okV = NoticeIcon(this, true).apply { visibility = View.GONE; contentDescription = L("Seç", "Select"); setOnClickListener { finishPick(sel.toList()) } }
        for (b in listOf(selAllV, moveV, trashV, penV)) tb.addView(b, LinearLayout.LayoutParams(dp(44), dp(44)))
        tb.addView(okV, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4); marginEnd = dp(4) })

        gv = GridView(this).apply {
            numColumns = 3; horizontalSpacing = dp(2); verticalSpacing = dp(2)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH; setBackgroundColor(bg)
            selector = ColorDrawable(Color.TRANSPARENT)
        }
        emptyV = tv("", 16f, 0xFF999999.toInt()).apply { gravity = Gravity.CENTER }
        gv.emptyView = emptyV
        val ad = object : BaseAdapter() {
            override fun getCount() = media.size
            override fun getItem(p: Int) = media[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View {
                val c = (v as? Cell) ?: Cell()
                val f = media[p]
                c.badge.visibility = if (isVid(f)) View.VISIBLE else View.GONE
                c.setSel(selMode, f in sel)
                c.img.tag = f.path
                val hit = thumbs.get(f.path)
                if (hit != null) c.img.setImageBitmap(hit)
                else {
                    c.img.setImageDrawable(null)
                    pool.execute {
                        if (c.img.tag == f.path) {
                            val b = loadThumb(f)
                            if (b != null) runOnUiThread { if (c.img.tag == f.path) c.img.setImageBitmap(b) }
                        }
                    }
                }
                return c
            }
        }
        gridAd = ad; gv.adapter = ad
        gv.setOnItemClickListener { _, _, p, _ ->
            if (p !in media.indices) return@setOnItemClickListener
            val f = media[p]
            if (pickReq) pickTap(f)
            else if (selMode) { if (!sel.remove(f)) sel.add(f); selectionChanged() }
            else Viewer(media.toMutableList(), p) { gridAd?.notifyDataSetChanged(); updateChrome(); updateEmpty() }
        }
        gv.setOnItemLongClickListener { _, _, p, _ ->
            // Kalem (seçim) modu açıkken duraklatılır; kapalıyken basılı tutulan resim .onemsiz klasörüne taşınır.
            if (!pickReq && !selMode && p in media.indices) removeMedia(media[p])
            true
        }
        val body = FrameLayout(this)
        body.addView(gv, FrameLayout.LayoutParams(-1, -1)); body.addView(emptyV, FrameLayout.LayoutParams(-1, -1))
        col.addView(body, LinearLayout.LayoutParams(-1, 0, 1f)); col.addView(tb, -1, dp(54))   // üst çubuk altta
        setContentView(col)
        initPick(intent)
        updateChrome(); updateEmpty()
        openRequested(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRequested(intent)
    }

    /**
     * Dosyalarım'dan gelen resmi hemen tam ekranda açar (tüm depolamanın taranmasını beklemez):
     * aynı klasördeki resim/videolar kaydırılabilir. Gezgin kapanınca Galerim de kapanır ve Dosyalarım'a dönülür.
     */
    private fun openRequested(i: Intent?) {
        if (i == null) return
        val p = i.getStringExtra(EXTRA_FILE)
        // Kamera / başka uygulamalardan "Aç" (VIEW) ve kameranın son çekim önizlemesi (REVIEW) istekleri
        val viewUri = if (p == null && (i.action == Intent.ACTION_VIEW || i.action == "com.android.camera.action.REVIEW")) i.data else null
        if (p == null && viewUri == null) return
        val f: File
        if (p != null) {
            i.removeExtra(EXTRA_FILE)
            f = File(p)
            if (!f.isFile) { toast(L("Dosya bulunamadı", "File not found")); return }
        } else {
            i.data = null
            f = resolveUri(viewUri!!) ?: run { toast(L("Dosya açılamadı", "Could not open file")); if (!isFinishing) finish(); return }
        }
        val sibs = (f.parentFile?.listFiles() ?: emptyArray<File>())
            .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase().let { e -> e in IMG || e in VID } }
            .map { it to it.lastModified() }.sortedByDescending { it.second }.map { it.first }.toMutableList()
        if (sibs.none { it.path == f.path }) sibs.add(0, f)
        viewer?.dlg?.dismiss()
        Viewer(sibs, sibs.indexOfFirst { it.path == f.path }) {
            gridAd?.notifyDataSetChanged(); updateChrome(); updateEmpty()
            if (!isFinishing) finish()
        }
    }

    /** content:// / file:// adresini gerçek dosyaya çevirir; yol bulunamazsa önbelleğe kopyalar. */
    private fun resolveUri(u: Uri): File? {
        // Dışarıdan gelen yol yalnızca paylaşılan depolama / önbellekteyse doğrudan açılır (özel veri klasörü açılmaz)
        if (u.scheme == "file") return u.path?.let { File(it) }?.takeIf { it.isFile && isPublicPath(this, it) }
        try {
            contentResolver.query(u, arrayOf("_data"), null, null, null)?.use { c ->
                if (c.moveToFirst()) { val p = c.getString(0); if (!p.isNullOrEmpty() && File(p).isFile && isPublicPath(this, File(p))) return File(p) }
            }
        } catch (e: Exception) {}
        return try {
            var name = "resim"
            contentResolver.query(u, arrayOf("_display_name"), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { name = it }
            }
            if (!name.contains('.')) {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(contentResolver.getType(u))
                if (ext != null) name = "$name.$ext"
            }
            val dir = File(cacheDir, "view").apply { deleteRecursively(); mkdirs() }
            val out = File(dir, name.replace('/', '_'))
            contentResolver.openInputStream(u)?.use { ins -> out.outputStream().use { ins.copyTo(it) } } ?: return null
            out
        } catch (e: Exception) { null }
    }

    private fun hasPerm() = StoragePerm.has(this)

    override fun onResume() {
        super.onResume()
        if (hasPerm()) { if (!loaded || System.currentTimeMillis() - lastScan > 20_000) scan() }
        else if (!asked) {
            asked = true
            StoragePerm.request(this)
        }
        updateEmpty()
    }

    /** Depolamadaki tüm resim/videoları bulur (Android klasörü ve gizli klasörler hariç), en yeni başta. */
    private fun scan() {
        if (scanning) return
        scanning = true
        Thread {
            // Rust (paralel tarama); kütüphane yoksa/hata verirse eski Kotlin yürüyüşü
            val sorted: List<File> = Native.scanMedia(root, File(root, "Android"), IMG + VID) ?: run {
                val found = ArrayList<Pair<File, Long>>()
                try {
                    val skip = File(root, "Android")
                    root.walkTopDown().onEnter { it != skip && (it == root || !it.name.startsWith(".")) }
                        .filter { it.isFile && !it.name.startsWith(".") }
                        .forEach { f -> val e = f.extension.lowercase(); if (e in IMG || e in VID) found.add(f to f.lastModified()) }
                } catch (e: Exception) {}
                found.sortedByDescending { it.second }.map { it.first }
            }
            runOnUiThread {
                scanning = false; loaded = true; lastScan = System.currentTimeMillis()
                media = sorted
                sel.retainAll(sorted.toSet())
                gridAd?.notifyDataSetChanged(); updateChrome(); updateEmpty()
            }
        }.start()
    }

    private fun updateEmpty() {
        emptyV.text = when {
            !hasPerm() -> L("Tüm dosyalara erişim izni gerekli", "All files access permission required")
            !loaded -> L("Yükleniyor…", "Loading…")
            else -> L("Görüntü veya video bulunamadı", "No images or videos found")
        }
    }

    // ======================= DOSYA SEÇİCİ (sistem "Şuradan aç" listesinde Galerim olarak görünür) =======================
    private fun initPick(i: Intent?) {
        val act = i?.action
        // Sistem foto seçicisi (PICK_IMAGES), eski PICK, GET_CONTENT ve OPEN_DOCUMENT isteklerini karşılar
        if (i == null || (act != Intent.ACTION_GET_CONTENT && act != Intent.ACTION_OPEN_DOCUMENT &&
                    act != Intent.ACTION_PICK && act != "android.provider.action.PICK_IMAGES")) return
        pickReq = true
        val max = i.getIntExtra("android.provider.extra.PICK_IMAGES_MAX", 1)
        pickMax = if (act == "android.provider.action.PICK_IMAGES") max.coerceAtLeast(1) else Int.MAX_VALUE
        pickMulti = if (act == "android.provider.action.PICK_IMAGES") max > 1 else i.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
        selMode = pickMulti
        val t = (i.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.singleOrNull() ?: i.type ?: "").lowercase()
        pickType = if (t.startsWith("image/")) "image" else if (t.startsWith("video/")) "video" else ""
    }

    private fun pickTap(f: File) {
        val vid = f.extension.lowercase() in VID
        if ((pickType == "image" && vid) || (pickType == "video" && !vid)) { toast(L("Bu dosya türü seçilemez", "This file type cannot be selected")); return }
        if (pickMulti) {
            if (!sel.remove(f)) { if (sel.size >= pickMax) { toast(L("En fazla $pickMax seçilebilir", "You can select at most $pickMax")); return }; sel.add(f) }
            selectionChanged()
        } else finishPick(listOf(f))
    }

    private fun finishPick(files: List<File>) {
        if (files.isEmpty()) { toast(L("Önce bir resim seçin", "Select an image first")); return }
        val uris = files.map { uri(it) }
        val r = Intent().setData(uris[0]).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val cd = ClipData.newUri(contentResolver, "galeri", uris[0])
        for (k in 1 until uris.size) cd.addItem(ClipData.Item(uris[k]))
        r.clipData = cd
        setResult(RESULT_OK, r); finish()
    }

    private fun updateChrome() {
        if (pickReq) {
            titleV.text = if (pickMulti && sel.isNotEmpty()) L("${sel.size} seçili", "${sel.size} selected") else L("Galerim", "My Gallery")
            selAllV.visibility = if (pickMulti) View.VISIBLE else View.GONE
            moveV.visibility = View.GONE; trashV.visibility = View.GONE; penV.visibility = View.GONE
            okV.visibility = if (pickMulti) View.VISIBLE else View.GONE
            return
        }
        titleV.text = if (selMode) L("${sel.size} seçili", "${sel.size} selected") else L("Galerim", "My Gallery")
        val vis = if (selMode) View.VISIBLE else View.GONE
        selAllV.visibility = vis; moveV.visibility = vis; trashV.visibility = vis
        val a = if (sel.isEmpty()) 0.4f else 1f
        moveV.alpha = a; trashV.alpha = a
        penV.setColorFilter(if (selMode) accent else Color.WHITE)
    }

    private fun selectionChanged() { updateChrome(); gridAd?.notifyDataSetChanged() }

    private fun setSelMode(on: Boolean) {
        selMode = on
        if (!on) sel.clear()
        selectionChanged()
    }

    private fun selectAll() {
        if (media.isNotEmpty() && sel.containsAll(media)) sel.clear() else sel.addAll(media)
        selectionChanged()
    }

    // ======================= SİL / TAŞI =======================

    /** Seçilenleri onay sormadan ana dizindeki gizli .onemsiz klasörüne taşır. */
    private fun deleteSelected() {
        if (sel.isEmpty()) { toast(L("Önce taşınacak resimleri seçin", "Select the images to move first")); return }
        val items = sel.toList(); sel.clear()
        Thread {
            val gone = HashSet<String>()
            items.forEach { f -> if (moveToOnemsiz(f)) gone.add(f.path) }
            if (gone.isNotEmpty()) try { MediaScannerConnection.scanFile(this, gone.toTypedArray(), null, null) } catch (e: Exception) {}
            runOnUiThread {
                media = media.filter { it.path !in gone }
                gone.forEach { thumbs.remove(it) }
                if (gone.size < items.size) toast(L("${items.size - gone.size} öğe taşınamadı", "Could not move ${items.size - gone.size} items"))
                selectionChanged(); updateEmpty()
            }
        }.start()
    }

    private fun moveSelected() {
        if (sel.isEmpty()) { toast(L("Önce taşınacak resimleri seçin", "Select the images to move first")); return }
        val items = sel.toList()
        FolderPicker(items.size) { dest -> doMove(dest, items) }
    }

    private fun doMove(dest: File, items: List<File>) {
        if (!dest.isDirectory || !dest.canWrite()) { toast(L("Bu klasöre yazılamıyor", "Cannot write to this folder")); return }
        prefs.edit().putString("lastDest", dest.path).apply()
        sel.clear(); selectionChanged()
        toast(L("Taşınıyor…", "Moving…"))
        Thread {
            val moved = HashMap<String, File>()
            var failed = 0
            items.forEach { f ->
                if (!f.exists() || f.parentFile?.path == dest.path) return@forEach
                val t = uniqueFile(dest, f.name)
                var ok = false
                try {
                    if (f.renameTo(t)) ok = true
                    else {
                        f.copyTo(t, overwrite = false)
                        t.setLastModified(f.lastModified())
                        if (f.delete()) ok = true else t.delete()
                    }
                } catch (e: Exception) { try { t.delete() } catch (x: Exception) {} }
                if (ok) moved[f.path] = t else failed++
            }
            if (moved.isNotEmpty()) try {
                MediaScannerConnection.scanFile(this, (moved.keys + moved.values.map { it.path }).toTypedArray(), null, null)
            } catch (e: Exception) {}
            runOnUiThread {
                media = media.map { moved[it.path] ?: it }
                moved.keys.forEach { thumbs.remove(it) }
                toast(
                    if (moved.isEmpty() && failed == 0) L("Taşınacak öğe yok", "Nothing to move")
                    else if (failed > 0) L("${moved.size} öğe taşındı, $failed öğe taşınamadı", "${moved.size} items moved, $failed could not be moved")
                    else L("${moved.size} öğe ${dest.name} klasörüne taşındı", "${moved.size} items moved to ${dest.name}")
                )
                selectionChanged()
            }
        }.start()
    }

    /** Hedef klasör seçici: klasörlerde gezin, yeni klasör oluştur, "Buraya taşı". */
    private inner class FolderPicker(val count: Int, val onPick: (File) -> Unit) {
        val dlg = Dialog(this@GalleryActivity, android.R.style.Theme_Black_NoTitleBar)
        var dir: File = root
        var kids = listOf<File>()
        val pathV = tv("", 16f, Color.WHITE).apply { typeface = Fonts.bold(context); maxLines = 1; ellipsize = TextUtils.TruncateAt.START }
        val moveB = Button(this@GalleryActivity)
        val lv = ListView(this@GalleryActivity).apply { divider = ColorDrawable(0xFF2E2E2E.toInt()); dividerHeight = dp(1); setBackgroundColor(bg) }

        fun hasUp() = dir.path != root.path && dir.parentFile != null

        val ad = object : BaseAdapter() {
            override fun getCount() = kids.size + (if (hasUp()) 1 else 0)
            override fun getItem(p: Int): Any = p
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View {
                val row = LinearLayout(this@GalleryActivity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(8)) }
                if (hasUp() && p == 0) {
                    row.addView(ImageView(this@GalleryActivity).apply { setImageDrawable(Icons.back()); setColorFilter(0xFFBBBBBB.toInt()); rotation = 90f; setPadding(dp(10), dp(10), dp(10), dp(10)) }, dp(48), dp(48))
                    row.addView(tv(L("Üst klasör", "Parent folder"), 18f, 0xFFBBBBBB.toInt()).apply { setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
                } else {
                    val f = kids[p - (if (hasUp()) 1 else 0)]
                    row.addView(ImageView(this@GalleryActivity).apply { setImageDrawable(Icons.folder()) }, dp(48), dp(48))
                    row.addView(tv(f.name, 18f, Color.WHITE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
                }
                return row
            }
        }

        fun load(d: File) {
            dir = d
            kids = (d.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: emptyList()).sortedBy { it.name.lowercase() }
            pathV.text = if (d.path == root.path) L("Ana bellek", "Internal storage") else L("Ana bellek", "Internal storage") + d.path.removePrefix(root.path).replace("/", " › ")
            moveB.text = L("Buraya taşı ($count)", "Move here ($count)")
            ad.notifyDataSetChanged()
            lv.setSelection(0)
        }

        fun newFolderHere() {
            promptText(L("Yeni klasör", "New folder"), "") { n ->
                val safe = n.replace('/', '_').replace('\\', '_').trim()
                if (safe.isEmpty() || safe == "." || safe == "..") return@promptText
                val nd = File(dir, safe)
                if (nd.isDirectory || nd.mkdirs()) load(nd) else toast(L("Klasör oluşturulamadı", "Could not create folder"))
            }
        }

        fun pick() {
            if (!dir.canWrite()) { toast(L("Bu klasöre yazılamıyor", "Cannot write to this folder")); return }
            dlg.dismiss(); onPick(dir)
        }

        init {
            val top = LinearLayout(this@GalleryActivity).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(bar); setPadding(dp(4), 0, dp(12), 0) }
            top.addView(iconBtn(Icons.close(), L("Vazgeç", "Cancel"), 0f) { dlg.dismiss() }, LinearLayout.LayoutParams(dp(44), dp(44)))
            top.addView(pathV, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(6), 0, 0, 0) })
            val bottom = LinearLayout(this@GalleryActivity).apply { setBackgroundColor(0xFF2A2A2A.toInt()); setPadding(dp(8), dp(8), dp(8), dp(8)) }
            bottom.addView(Button(this@GalleryActivity).apply { text = L("Yeni klasör", "New folder"); setOnClickListener { newFolderHere() } }, LinearLayout.LayoutParams(0, -2, 1f))
            moveB.setOnClickListener { pick() }
            bottom.addView(moveB, LinearLayout.LayoutParams(0, -2, 1.3f))
            val rootV = LinearLayout(this@GalleryActivity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg) }
            rootV.addView(top, LinearLayout.LayoutParams(-1, dp(54)))
            rootV.addView(lv, LinearLayout.LayoutParams(-1, 0, 1f))
            rootV.addView(bottom, LinearLayout.LayoutParams(-1, -2))
            lv.adapter = ad
            lv.setOnItemClickListener { _, _, p, _ ->
                if (hasUp() && p == 0) dir.parentFile?.let { load(it) }
                else { val i = p - (if (hasUp()) 1 else 0); if (i in kids.indices) load(kids[i]) }
            }
            dlg.setContentView(rootV)
            dlg.window?.apply { setLayout(-1, -1); setBackgroundDrawable(ColorDrawable(bg)) }
            val last = File(prefs.getString("lastDest", null) ?: "")
            load(if (last.isDirectory) last else root)
            dlg.show()
        }
    }

    // ======================= GALERİ (resim + video) =======================
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    private val fullPool = Executors.newFixedThreadPool(2)
    private val thumbs = object : LruCache<String, Bitmap>(maxOf(4096, (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt())) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** Video için yalnızca DONANIM çözücüleriyle çalışan oynatıcı (video yazılım codec'i devre dışı, geri dönüş yok); ses normal. */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun newHwPlayer(): ExoPlayer {
        val sel = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            // Yalnızca VİDEO için donanım zorunlu; ses (AAC, AC3...) çözücüleri zaten yazılımdır, süzülürse ses kaybolur
            if (mime.startsWith("video/")) all.filter { it.hardwareAccelerated && !it.softwareOnly } else all
        }
        val rf = DefaultRenderersFactory(this).setMediaCodecSelector(sel).setEnableDecoderFallback(false)
        return ExoPlayer.Builder(this, rf).build()
    }

    private fun isVid(f: File) = f.extension.lowercase() in VID

    /** fit=true: en büyük kenar maxDim'i geçmesin (tam ekran). fit=false: en küçük kenar >= maxDim (küçük resim). */
    private fun decodeImg(f: File, maxDim: Int, fit: Boolean): Bitmap? {
        Native.decodeImage(f.path, maxDim, fit)?.let { return it }   // Rust; desteklenmeyen biçimde (heic, svg, CMYK...) aşağıdaki Android yolu
        return try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            var s = 1
            if (fit) { while (maxOf(o.outWidth, o.outHeight) / s > maxDim) s *= 2 }
            else { while (minOf(o.outWidth, o.outHeight) / (s * 2) >= maxDim) s *= 2 }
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
        } catch (e: Throwable) { null } finally { try { r.release() } catch (e: Exception) {} }
    }

    /** Disk önbelleği: küçük resimler (ve video kareleri) uygulama yeniden açılınca tekrar çözülmesin. */
    private val thumbDir by lazy { File(cacheDir, "thumbs") }
    private val thumbPuts = java.util.concurrent.atomic.AtomicInteger()

    private fun loadThumb(f: File): Bitmap? {
        thumbs.get(f.path)?.let { return it }
        val vid = isVid(f)
        val tag = if (vid) TAG_VID else TAG_IMG
        var b = Native.thumbGet(f, thumbDir, tag)                       // Rust: diskteki JPEG
        if (b == null) {
            b = if (vid) videoFrame(f, 360) else decodeImg(f, 360, false)
            // Rust: JPEG olarak yaz (anahtar: yol+boyut+tarih). K2/K3: her 300 yazımda bir budama (uzun oturumda 96 MB aşılmasın, öksüz girdiler yaşlansın)
            if (b != null && Native.thumbPut(f, thumbDir, tag, b) && thumbPuts.incrementAndGet() % 300 == 0) Native.thumbTrim(thumbDir, THUMB_CACHE_MAX)
        }
        if (b != null) thumbs.put(f.path, b)
        return b
    }

    /** Basılı tutulan resim/videoyu silmez: ana dizindeki gizli ".onemsiz" klasörüne taşır ve listeden kaldırır. Onay sormaz. */
    private fun removeMedia(f: File): Boolean {
        val ok = moveToOnemsiz(f)
        if (ok) {
            media = media.filter { it.path != f.path }
            sel.remove(f); thumbs.remove(f.path)
            try { MediaScannerConnection.scanFile(this, arrayOf(f.path), null, null) } catch (e: Exception) {}
            gridAd?.notifyDataSetChanged(); updateChrome(); updateEmpty()
        } else toast(L("Taşınamadı: ${f.name}", "Could not move: ${f.name}"))
        return ok
    }

    /** Sihirli değnek: resmi temel düzenleyicide açar. Düzenleyicinin geri okuyla Galerim'e (tam ekran gezgine) dönülür. */
    private fun editFile(f: File) {
        if (!f.exists()) { toast(L("Dosya bulunamadı", "File not found")); return }
        try {
            editing = f
            startActivityForResult(EditActivity.newIntent(this, Uri.fromFile(f), realFilePath = f.path), REQ_EDIT)
        } catch (e: Throwable) { editing = null; toast(L("Düzenleyici açılamadı", "Could not open editor")) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_EDIT) return
        val f = editing; editing = null
        if (res == RESULT_OK) {
            if (f != null) {
                thumbs.remove(f.path)             // üzerine yazıldıysa eski küçük resmi at
                viewer?.reload(f)                 // tam ekran gezginde yeni hâlini göster
            }
            gridAd?.notifyDataSetChanged()
            lastScan = 0L                         // onResume'da yeniden tara: "farklı kaydet" ile oluşan yeni dosya listede görünsün
        }
    }

    private fun shareOne(f: File) {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: if (isVid(f)) "video/*" else "image/*"
        try {
            val u = uri(f)
            val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = ClipData.newRawUri("", u)
            startActivity(Intent.createChooser(i, L("Paylaş", "Share")))
        } catch (e: Exception) { Notice.show(this, L("Paylaşılamadı", "Could not share"), false) }
    }

    /** Resmi Google Lens'e gönderir (ortak kod: common/LensSearch.kt). */
    private fun lensSearch(f: File) = LensSearch.start(this) { f.inputStream() }

    private fun iconBtn(ic: Drawable, desc: String, rot: Float, click: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageDrawable(ic); setColorFilter(Color.WHITE); rotation = rot; contentDescription = desc
            setPadding(dp(10), dp(10), dp(10), dp(10)); setOnClickListener { click() }
        }

    /** Kare hücre: küçük resim + videolarda oynat rozeti + seçim işareti. */
    private inner class Cell : FrameLayout(this@GalleryActivity) {
        val img = ImageView(this@GalleryActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF2A2A2A.toInt()) }
        val badge = ImageView(this@GalleryActivity).apply {
            setImageDrawable(Icons.play()); setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply { setShape(GradientDrawable.OVAL); setColor(0x99000000.toInt()) }
        }
        val shade = View(this@GalleryActivity).apply { setBackgroundColor(0x553C8DFF); visibility = View.GONE }
        val chk = ImageView(this@GalleryActivity).apply { setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE }
        init {
            addView(img, FrameLayout.LayoutParams(-1, -1))
            addView(shade, FrameLayout.LayoutParams(-1, -1))
            addView(badge, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(5), 0, 0, dp(5)) })
            addView(chk, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        }
        fun setSel(mode: Boolean, on: Boolean) {
            shade.visibility = if (mode && on) View.VISIBLE else View.GONE
            chk.visibility = if (mode) View.VISIBLE else View.GONE
            chk.setImageDrawable(if (on) Icons.check() else null)
            chk.background = GradientDrawable().apply {
                setShape(GradientDrawable.OVAL)
                if (on) { setColor(accent); setStroke(dp(2), Color.WHITE) } else { setColor(0x44000000); setStroke(dp(2), 0xCCFFFFFF.toInt()) }
            }
        }
        override fun onMeasure(w: Int, h: Int) { super.onMeasure(w, w) }
    }

    /** Tam ekran sayfa: resim ya da video. Video sayfa seçilince otomatik başlar. */
    private inner class Pg(val f: File) {
        val vid = isVid(f)
        val root = FrameLayout(this@GalleryActivity).apply { setBackgroundColor(Color.BLACK) }
        val img: ImageView = if (isVid(f)) ImageView(this@GalleryActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER } else ZoomImageView(this@GalleryActivity).apply { onTap = { toggle() } }
        val play = ImageView(this@GalleryActivity).apply {
            setImageDrawable(Icons.play()); setPadding(dp(20), dp(20), dp(20), dp(20)); visibility = View.GONE
            background = GradientDrawable().apply { setShape(GradientDrawable.OVAL); setColor(0x99000000.toInt()) }
        }
        val seek = SeekBar(this@GalleryActivity).apply { max = 100 }
        var player: ExoPlayer? = null
        var sv: SurfaceView? = null
        var dead = false
        var active = false
        var seeking = false
        val tick: Runnable = object : Runnable {
            override fun run() {
                val pl = player
                if (pl == null || dead || !active) return
                val d = pl.duration
                if (d > 0 && !seeking) { seek.max = d.toInt(); seek.progress = pl.currentPosition.toInt() }
                ui.postDelayed(this, 250)
            }
        }

        /** Videoyu en-boy oranını koruyarak ekrana sığdırır. */
        fun fitVideo(w0: Int, h0: Int, par: Float) {
            val v = sv ?: return
            val rw = root.width; val rh = root.height
            if (rw == 0 || rh == 0) { root.post { if (!dead) fitVideo(w0, h0, par) }; return }
            val ar = w0 * par / h0
            var w = rw; var h = (rw / ar).toInt()
            if (h > rh) { h = rh; w = (rh * ar).toInt() }
            v.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        }

        fun activate() {
            if (!vid || dead) return
            active = true
            val view = sv ?: SurfaceView(this@GalleryActivity).also { sv = it; root.addView(it, 0, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)) }
            img.visibility = View.VISIBLE; play.visibility = View.GONE; seek.progress = 0
            val pl = newHwPlayer()
            player = pl
            pl.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(vs: VideoSize) { if (vs.width > 0 && vs.height > 0) fitVideo(vs.width, vs.height, vs.pixelWidthHeightRatio) }
                override fun onRenderedFirstFrame() { if (active && !dead) img.visibility = View.GONE }
                override fun onPlaybackStateChanged(st: Int) { if (st == Player.STATE_ENDED) play.visibility = View.VISIBLE }
                override fun onPlayerError(e: PlaybackException) {
                    Notice.show(this@GalleryActivity, L("Video oynatılamadı (donanım codec'i yok)", "Could not play video (no hardware codec)"), false)
                    img.visibility = View.VISIBLE
                }
            })
            pl.setVideoSurfaceView(view)
            pl.setMediaItem(MediaItem.fromUri(Uri.fromFile(f)))
            pl.playWhenReady = true
            pl.prepare()
            ui.removeCallbacks(tick); ui.post(tick)
        }

        fun deactivate() {
            active = false; ui.removeCallbacks(tick)
            player?.let { try { it.release() } catch (e: Exception) {} }
            player = null
            sv?.let { root.removeView(it) }
            sv = null
            if (vid) { img.visibility = View.VISIBLE; play.visibility = View.GONE; seek.progress = 0 }
        }

        fun dispose() { dead = true; deactivate() }

        /** Düzenleyiciden dönünce resmi diskten yeniden yükler. */
        fun reload() {
            if (vid || dead) return
            fullPool.execute {
                val b = decodeImg(f, 2400, true)
                runOnUiThread { if (!dead && b != null) { img.setPadding(0, 0, 0, 0); img.setImageBitmap(b) } }
            }
        }

        fun pause() {
            val pl = player ?: return
            if (active && pl.isPlaying) { pl.pause(); play.visibility = View.VISIBLE }
        }

        fun toggle() {
            if (!vid || !active) return
            val pl = player ?: return
            if (pl.isPlaying) { pl.pause(); play.visibility = View.VISIBLE }
            else {
                if (pl.playbackState == Player.STATE_ENDED) pl.seekTo(0)
                pl.play(); play.visibility = View.GONE; ui.removeCallbacks(tick); ui.post(tick)
            }
        }

        init {
            root.addView(img, FrameLayout.LayoutParams(-1, -1))
            if (vid) {
                root.addView(play, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
                root.addView(seek, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(16)) })
                seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) player?.seekTo(p.toLong()) }
                    override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
                    override fun onStopTrackingTouch(sb: SeekBar?) { seeking = false }
                })
            }
            root.isClickable = true
            root.setOnClickListener { toggle() }
            fullPool.execute {
                val b = if (vid) loadThumb(f) else decodeImg(f, 2400, true)
                runOnUiThread {
                    if (!dead) {
                        if (b != null) img.setImageBitmap(b)
                        else if (!vid) { img.setPadding(dp(110), dp(110), dp(110), dp(110)); img.setImageDrawable(Icons.file()) }
                    }
                }
            }
        }
    }

    /** Tam ekran gezgin: parmakla kaydırma + üst barda geri/ileri + paylaş. */
    private inner class Viewer(val data: MutableList<File>, start: Int, val changed: () -> Unit) {
        val dlg = Dialog(this@GalleryActivity, android.R.style.Theme_Black_NoTitleBar)
        val holders = HashMap<Int, Pg>()
        var cur = start
        val pager = ViewPager(this@GalleryActivity)
        val nameV = tv("", 16f, Color.WHITE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; typeface = Fonts.bold(context) }
        val countV = tv("", 12f, 0xFFAAAAAA.toInt())
        val trashB = iconBtn(Icons.delete(), L("Sil (.onemsiz klasörüne taşı)", "Delete (move to .onemsiz)"), 0f) { if (data.isNotEmpty()) delFile(data[cur]) }
        val lensB = iconBtn(Icons.lens(), L("Google Lens", "Google Lens"), 0f) { if (data.isNotEmpty()) lensSearch(data[cur]) }
        val editB = iconBtn(Icons.magic(), L("Düzenle", "Edit"), 0f) { if (data.isNotEmpty()) editFile(data[cur]) }

        val adapter = object : PagerAdapter() {
            override fun getCount() = data.size
            override fun isViewFromObject(v: View, o: Any) = v === o
            override fun getItemPosition(o: Any) = PagerAdapter.POSITION_NONE
            override fun instantiateItem(c: ViewGroup, p: Int): Any {
                val f = data[p]
                val pg = Pg(f)
                holders[p] = pg
                c.addView(pg.root, -1, -1)
                if (p == cur) pg.activate()
                return pg.root
            }
            override fun destroyItem(c: ViewGroup, p: Int, o: Any) {
                val v = o as View
                val e = holders.entries.firstOrNull { it.value.root === v }
                if (e != null) { e.value.dispose(); holders.remove(e.key) }
                c.removeView(v)
            }
        }

        fun refreshBar() {
            if (data.isEmpty()) return
            nameV.text = data[cur].name
            countV.text = "${cur + 1} / ${data.size}"
            lensB.visibility = if (isVid(data[cur])) View.GONE else View.VISIBLE
            editB.visibility = if (data[cur].extension.lowercase() in EDITABLE) View.VISIBLE else View.GONE   // video / gif / svg düzenlenmez
        }

        fun reload(f: File) { holders.values.firstOrNull { it.f.path == f.path }?.reload() }

        fun go(d: Int) { val n = cur + d; if (n in data.indices) pager.setCurrentItem(n, true) }

        fun delFile(f: File) {
            val i = data.indexOf(f)
            if (i < 0 || !removeMedia(f)) return
            data.removeAt(i)
            if (data.isEmpty()) { dlg.dismiss(); return }
            cur = minOf(i, data.size - 1)
            adapter.notifyDataSetChanged()
            pager.setCurrentItem(cur, false)
            refreshBar()
        }

        fun pauseVideo() { holders[cur]?.pause() }

        init {
            val top = LinearLayout(this@GalleryActivity).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(bar); setPadding(dp(4), 0, dp(4), 0) }
            top.addView(iconBtn(Icons.back(), L("Geri", "Back"), 0f) { dlg.dismiss() }, LinearLayout.LayoutParams(dp(44), dp(44)))
            val col = LinearLayout(this@GalleryActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), 0, dp(6), 0) }
            col.addView(nameV); col.addView(countV)
            top.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(trashB, LinearLayout.LayoutParams(dp(44), dp(44)))   // arama (Lens) butonunun hemen solunda
            top.addView(lensB, LinearLayout.LayoutParams(dp(44), dp(44)))
            top.addView(editB, LinearLayout.LayoutParams(dp(44), dp(44)))   // Paylaş'ın hemen solunda
            top.addView(iconBtn(Icons.share(), L("Paylaş", "Share"), 0f) { if (data.isNotEmpty()) shareOne(data[cur]) }, LinearLayout.LayoutParams(dp(44), dp(44)))
            val rootV = LinearLayout(this@GalleryActivity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
            rootV.addView(pager, LinearLayout.LayoutParams(-1, 0, 1f))
            rootV.addView(top, LinearLayout.LayoutParams(-1, dp(54)))   // üst bar altta
            pager.adapter = adapter
            pager.setCurrentItem(cur, false)
            pager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
                override fun onPageSelected(p: Int) {
                    if (p != cur) { holders[cur]?.deactivate(); cur = p; holders[p]?.activate() }
                    refreshBar()
                }
            })
            dlg.setContentView(rootV)
            dlg.window?.apply {
                setLayout(-1, -1); setBackgroundDrawable(ColorDrawable(Color.BLACK))
                addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            dlg.setOnDismissListener {
                holders.values.toList().forEach { it.dispose() }; holders.clear()
                if (this@GalleryActivity.viewer === this@Viewer) this@GalleryActivity.viewer = null
                changed()
            }
            this@GalleryActivity.viewer = this@Viewer
            refreshBar()
            dlg.show()
        }
    }

    override fun onPause() { super.onPause(); viewer?.pauseVideo() }
    override fun onDestroy() { viewer?.dlg?.dismiss(); pool.shutdownNow(); fullPool.shutdownNow(); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (selMode && !pickReq) setSelMode(false) else super.onBackPressed() }
}

/** Resim sayfası: iki parmakla yakınlaştırma/uzaklaştırma, yakınken sürükleme, çift dokunma ile 1x/3x. */
class ZoomImageView(c: Context) : ImageView(c) {
    private val m = Matrix()
    private val v = FloatArray(9)
    private var base = 1f
    private var scale = 1f
    private val maxMul = 6f
    var onTap: (() -> Unit)? = null
    private var lastX = 0f; private var lastY = 0f; private var dragging = false

    private val sgd = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val target = (scale * d.scaleFactor).coerceIn(1f, maxMul)
            val f = target / scale
            m.postScale(f, f, d.focusX, d.focusY); scale = target
            fix(); imageMatrix = m; return true
        }
    })
    private val gd = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val target = if (scale > 1.01f) 1f else 3f
            val f = target / scale
            m.postScale(f, f, e.x, e.y); scale = target
            fix(); imageMatrix = m; parent?.requestDisallowInterceptTouchEvent(scale > 1.01f); return true
        }
    })

    init { scaleType = ScaleType.MATRIX }

    override fun setImageBitmap(bm: android.graphics.Bitmap?) { super.setImageBitmap(bm); resetFit() }
    override fun setImageDrawable(d: Drawable?) { super.setImageDrawable(d); resetFit() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); resetFit() }

    private fun resetFit() {
        val d = drawable ?: return
        if (width == 0 || height == 0 || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        val dw = d.intrinsicWidth.toFloat(); val dh = d.intrinsicHeight.toFloat()
        base = minOf(width / dw, height / dh)
        m.reset(); m.postScale(base, base)
        m.postTranslate((width - dw * base) / 2f, (height - dh * base) / 2f)
        scale = 1f; imageMatrix = m
    }

    /** Resmi ekran dışına kaçırmaz; küçükse ortalar. */
    private fun fix() {
        val d = drawable ?: return
        m.getValues(v)
        val w = d.intrinsicWidth * v[Matrix.MSCALE_X]; val h = d.intrinsicHeight * v[Matrix.MSCALE_Y]
        var dx = 0f; var dy = 0f
        val x = v[Matrix.MTRANS_X]; val y = v[Matrix.MTRANS_Y]
        dx = if (w <= width) (width - w) / 2f - x else if (x > 0) -x else if (x + w < width) width - (x + w) else 0f
        dy = if (h <= height) (height - h) / 2f - y else if (y > 0) -y else if (y + h < height) height - (y + h) else 0f
        m.postTranslate(dx, dy)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sgd.onTouchEvent(e); gd.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; dragging = false }
            MotionEvent.ACTION_POINTER_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); dragging = false }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) parent?.requestDisallowInterceptTouchEvent(true)
                else if (scale > 1.01f && !sgd.isInProgress) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (dragging) { m.postTranslate(e.x - lastX, e.y - lastY); fix(); imageMatrix = m }
                    dragging = true; lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(i); lastY = e.getY(i); dragging = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { dragging = false; if (scale <= 1.01f) parent?.requestDisallowInterceptTouchEvent(false) }
        }
        return true
    }
}
