package github.idrisokys.myl

import github.idrisokys.myl.common.Notice
import github.idrisokys.myl.fileserver.FileServerService
import github.idrisokys.myl.qs.QsPermActivity
import github.idrisokys.myl.qs.ReceiverService
import github.idrisokys.myl.qs.SendPopup

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ComponentName
import android.content.ContentUris
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.LauncherApps.ShortcutQuery
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.hypot

class MainActivity : Activity() {

    // ---------- Veri modelleri ----------
    class Folder(var name: String, val children: MutableList<String>)
    class Sc(val pkg: String, val id: String, var label: String)
    class Row(
        val title: String,
        val sub: String?,
        val icon: Bitmap?,
        val onLong: (() -> Unit)? = null,   // basılı tutma (kişilerde: WhatsApp sohbeti)
        val spacer: Boolean = false,        // sonuçlar arasındaki dokunulmaz boş satır
        val key: String? = null,            // uygulama sonuçlarında "app:<component>" (basılı tutunca menü açar)
        val web: WebActions? = null,        // Google / Yandex / Play Store düğmeleri olan arama satırı
        val action: () -> Unit
    )

    /** Arama satırının sağındaki düğmelerin eylemleri (Google · Yandex · Play Store). */
    class WebActions(val google: () -> Unit, val yandex: () -> Unit, val play: () -> Unit, val notes: () -> Unit)

    /**
     * Listede gösterilen bir uygulama girişi.
     * Normal uygulamalar LauncherApps'ten (CATEGORY_LAUNCHER), Android TV uygulamaları ise
     * PackageManager'dan (CATEGORY_LEANBACK_LAUNCHER) gelir; LauncherApps TV-only uygulamaları döndürmez.
     */
    private class AppEntry(
        val componentName: ComponentName,
        val label: String,
        private val info: LauncherActivityInfo?,
        private val tvInfo: ResolveInfo?,
        val tv: Boolean
    ) {
        fun icon(pm: PackageManager): Drawable? =
            if (info != null) info.getBadgedIcon(0) else tvInfo?.loadIcon(pm)
    }

    /** Arka planda hazırlanan, ana thread'e hazır halde teslim edilen uygulama listesi. */
    private class Snapshot(
        val apps: LinkedHashMap<String, AppEntry>,
        val labels: HashMap<String, String>,   // uygulama adları (arka planda okunur)
        val norms: HashMap<String, String>,    // arama için sadeleştirilmiş adlar
        val newIcons: Map<String, Bitmap>
    )

    private lateinit var launcherApps: LauncherApps
    private lateinit var prefs: SharedPreferences
    private val me: UserHandle = Process.myUserHandle()

    // Bu koleksiyonlara YALNIZCA ana thread dokunur.
    private val apps = LinkedHashMap<String, AppEntry>()   // "app:<component>"
    private val folders = LinkedHashMap<String, Folder>()              // "folder:<uuid>"
    private val shortcuts = LinkedHashMap<String, Sc>()                // "sc:<pkg>/<id>"
    private val order = mutableListOf<String>()                        // olması gereken sıra
    private val iconCache = HashMap<String, Bitmap>()                  // hazır, boyutlandırılmış simgeler
    private val labels = HashMap<String, String>()                     // uygulama adları (ana thread'de kaynak okumamak için)
    private val normLabels = HashMap<String, String>()                 // arama için sadeleştirilmiş adlar

    // Adaptörün o an gösterdiği durum (DiffUtil için)
    private var shownKeys: List<String> = emptyList()
    private var shownSigs: List<String> = emptyList()

    // ---------- Arka plan işleri ----------
    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val searchExec: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var curContacts: List<Row> = emptyList()   // geçerli sorgunun kişi sonuçları
    // Simgeleri çok çekirdekte paralel hazırlamak için (soğuk açılışı hızlandırır); boşta kalınca thread'ler kapanır.
    private val iconPool: ExecutorService =
        (Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(2, 4)) as ThreadPoolExecutor).apply {
            setKeepAliveTime(5, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    private var loading = false
    private var pendingReload = false
    private var lastReloadAt = 0L                       // son tamamlanan yüklemenin zamanı (elapsedRealtime)
    private var lastRefreshAt = 0L
    private val dirtyPkgs = HashSet<String>()           // adı yeniden okunması gereken paketler (güncelleme/kurulum)
    private var dirtyAll = false
    private var loadedOnce = false                 // ilk uygulama listesi geldi mi?
    private var pendingPinIntent: Intent? = null   // liste gelmeden önce gelen kısayol isteği
    @Volatile private var searchGen = 0
    private val reloadRunnable = Runnable { startReload() }

    private val collator: Collator = Collator.getInstance(Locale.getDefault())
    private val trLocale: Locale = Locale.forLanguageTag("tr-TR")
    private val density by lazy { resources.displayMetrics.density }
    private val iconPx by lazy { dp(56) }

    // ---------- UI ----------
    private lateinit var root: LinearLayout
    private lateinit var search: EditText
    private lateinit var grid: RecyclerView
    private lateinit var results: ListView
    private lateinit var gridAdapter: GridAdapter
    private val rows = mutableListOf<Row>()
    private var folderDialog: Dialog? = null
    private var askedContacts = false
    private var pendingCallNumber: String? = null   // CALL_PHONE izni beklenirken
    private lateinit var notesBtn: ImageView   // kalem: dokun = Notlarım, basılı tut = dosya sunucusu aç/kapat (açıkken mavi)
    private var fsShown = FileServerService.running
    private lateinit var qsBtn: ImageView       // Hızlı Paylaş: dokun = aç/kapat; açıkken simge "ON" olur
    private lateinit var actionBtn: ImageView   // normalde Dosyalarım (basılı tut: menü), düzenleme modunda klasör ekle
    private var editMode = false

    private fun dp(v: Int) = (v * density).toInt()

    // ---------- Yaşam döngüsü ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcherApps = getSystemService(LauncherApps::class.java)
        prefs = getSharedPreferences("myl", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        buildUi()
        // Hiç kayıtlı düzen yoksa (yeni kurulum) Link klasöründeki düzen, izin verilince bir kereliğine geri yüklenir.
        if (!prefs.contains("order") && !prefs.contains("restore_pending")) prefs.edit().putBoolean("restore_pending", true).apply()
        loadPrefs()
        ReceiverService.stateListener = { main.post { if (!isDestroyed) updateQsBtn() } }
        ReceiverService.eventListener = { msg -> main.post { if (!isDestroyed) toast(msg) } }   // Dosya alındı / gönderildi: şeffaf mesaj
        FileServerService.stateListener = { main.post { if (!isDestroyed) updateFsBtn() } }
        updateQsBtn()
        updateFsBtn()
        cleanOldShareTargets()
        startReload()
        launcherApps.registerCallback(callback)
        registerReceiver(dateReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        handleIntent(intent)
    }

    private val firstSetup by lazy { github.idrisokys.myl.common.FirstSetup(this) {} }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Ana ekrana her dönüşte uygulama listesi artık yeniden taranmaz.
        // Kurulum / kaldırma / güncelleme LauncherApps.Callback ile (pkgChanged) yakalanır.
        root.post { refreshWindow() }
        updateQsBtn()
        updateFsBtn()
        updateDateHint()
        tryAutoRestore()          // izin sonradan verildiyse yeni kurulumdaki düzen şimdi geri gelir
        if (github.idrisokys.myl.common.FirstSetup.pending(this)) firstSetup.resume()   // ilk açılış: varsayılan başlatıcı, sonra asistan (bir kerelik)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refreshWindow()
    }

    /** Kilit ekranından dönüşte pencere boş kalırsa (yalnız duvar kağıdı) yerleşimi ve çizimi zorla yeniler. */
    private fun refreshWindow() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshAt < REFRESH_MIN_MS) return
        lastRefreshAt = now
        root.requestApplyInsets()
        root.requestLayout()
        root.invalidate()
        grid.invalidate()
    }

    override fun onDestroy() {
        ReceiverService.stateListener = null
        ReceiverService.eventListener = null
        FileServerService.stateListener = null
        sendPopup?.dispose()
        launcherApps.unregisterCallback(callback)
        try { unregisterReceiver(dateReceiver) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        worker.shutdown()
        searchExec.shutdown()
        iconPool.shutdown()
        folderDialog?.dismiss()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (search.text.isNotEmpty() || search.hasFocus()) closeSearch()
        else if (editMode) setEditMode(false)
        // Ana ekranda geri tuşu hiçbir şey yapmaz
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (rc == REQ_CALL) {
            val n = pendingCallNumber
            pendingCallNumber = null
            if (n != null) {
                if (r.isNotEmpty() && r[0] == PackageManager.PERMISSION_GRANTED) startCall(n) else dial(n)
            }
            return
        }
        updateResults(search.text.toString())
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        if (i.action == "android.content.pm.action.CONFIRM_PIN_SHORTCUT") {
            if (!loadedOnce) { pendingPinIntent = i; return }
            try {
                val req = launcherApps.getPinItemRequest(i) ?: return
                val info = req.shortcutInfo ?: return
                if (req.isValid && req.accept()) {
                    addShortcut(info, pin = false)
                }
            } catch (e: Exception) {
                toast(L("Kısayol eklenemedi", "Could not add shortcut"))
            }
        } else if (i.hasCategory(Intent.CATEGORY_HOME)) {
            closeSearch()
            setEditMode(false)
            folderDialog?.dismiss()
            grid.scrollToPosition(0)
        }
    }

    private val callback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String?, user: UserHandle?) = pkgChanged(packageName)
        override fun onPackageAdded(packageName: String?, user: UserHandle?) = pkgChanged(packageName)
        override fun onPackageChanged(packageName: String?, user: UserHandle?) = pkgChanged(packageName)
        override fun onPackagesAvailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) =
            packageNames?.forEach { pkgChanged(it) } ?: Unit
        override fun onPackagesUnavailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) =
            packageNames?.forEach { pkgChanged(it) } ?: Unit
    }

    /** Sadece değişen paketin simgesini geçersiz kıl; art arda gelen olayları tek yüklemede birleştir. */
    private fun pkgChanged(pkg: String?) {
        if (pkg == null) { iconCache.clear(); dirtyAll = true }
        else { iconCache.keys.removeAll { it.startsWith("app:$pkg/") || it.startsWith("sc:$pkg/") }; dirtyPkgs.add(pkg) }
        main.removeCallbacks(reloadRunnable)
        main.postDelayed(reloadRunnable, 250)
    }

    // ---------- Arayüz ----------
    private fun buildUi() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setOnApplyWindowInsetsListener { v, ins ->
            if (Build.VERSION.SDK_INT >= 30) {
                // Klavye boşluğunu yalnızca arama kutusu odaktayken uygula; aksi halde kilit ekranından
                // dönüşte bayat bir IME değeri tüm içeriği ekran dışına sıkıştırabilir.
                val types = if (::search.isInitialized && search.hasFocus())
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
                else WindowInsets.Type.systemBars()
                val i = ins.getInsets(types)
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    ins.systemWindowInsetLeft, ins.systemWindowInsetTop,
                    ins.systemWindowInsetRight, ins.systemWindowInsetBottom
                )
                @Suppress("DEPRECATION")
                ins.consumeSystemWindowInsets()
            }
        }

        // Üst çubuk: arama kutusu + küçük "düzenle" düğmesi
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        // Tüm düğmeler ve arama kutusu tek parça yarı saydam hap içinde
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(25).toFloat()
                setColor(0x66000000)
            }
        }
        bar.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        search = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(0xAAFFFFFF.toInt())
            hint = todayHint()
            textSize = 20f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(4), 0, dp(4), 0)
            background = null
            gravity = Gravity.CENTER   // boşken gün ismi ekranın ortasında; yazmaya başlayınca sola yaslanır
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun afterTextChanged(e: Editable?) {
                    val g = if (e.isNullOrEmpty()) Gravity.CENTER else (Gravity.CENTER_VERTICAL or Gravity.START)
                    if (gravity != g) gravity = g
                }
            })
        }
        // Kamera düğmesi (aramanın solunda): dokun = Galerim, basılı tut = varsayılan kamera
        val camBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_camera)
            contentDescription = L("Kamera", "Camera")
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0)
            }
            setOnClickListener { openGallery() }
            setOnLongClickListener { openCamera(); true }
        }
        pill.addView(camBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(0) })
        // Hızlı Paylaş düğmesi (kameranın yanında): dokun = aç/kapat. Açıkken simge "ON" olur (renk değişmez).
        qsBtn = ImageView(this).apply {
            setImageDrawable(DayDrawable(dayNumber(), ReceiverService.enabled(this@MainActivity)))
            contentDescription = L("Hızlı Paylaş", "Quick Share")
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0)
            }
            setOnClickListener { toggleQuickShare() }   // ilk basış aç, ikinci basış kapat (aralarında bekleme süresi var)
            setOnLongClickListener { openSendPopup(); true }                                          // basılı tut: açık cihazlar penceresi (her basışta yeniden taranır)
        }
        pill.addView(qsBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(0) })
        pill.addView(search, LinearLayout.LayoutParams(0, dp(46), 1f))

        notesBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_edit)
            contentDescription = L("Notlarım", "My Notes")
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0)
            }
            // Dokun: Notlarım açılır. Basılı tut: dosya sunucusu açılır/kapanır (açıkken simge mavi)
            setOnClickListener { openNotes() }
            setOnLongClickListener { toggleFileServer(); true }
        }
        actionBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_menu_folder)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0)
            }
            // Dokun: Dosyalarım açılır (düzenleme modunda klasör seçici). Basılı tut: menü (düzenleme modu, ayarlar...)
            setOnClickListener { if (editMode) showFolderPicker() else openFiles() }
            setOnLongClickListener { showSettingsMenu(this); true }
        }
        pill.addView(actionBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(0) })
        pill.addView(notesBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(0) })

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Uygulama ızgarası (sağdan sola 4 sütun, aşağı doğru sonsuz)
        val frame = FrameLayout(this)
        gridAdapter = GridAdapter()
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 4)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            clipToPadding = false
            setPadding(dp(8), 0, dp(8), dp(24))
            adapter = gridAdapter
            overScrollMode = View.OVER_SCROLL_NEVER
            setHasFixedSize(true)
            setItemViewCacheSize(12)
            recycledViewPool.setMaxRecycledViews(0, 32)
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        frame.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        touchHelper.attachToRecyclerView(grid)

        // Arama sonuçları
        results = ListView(this).apply {
            divider = null
            visibility = View.GONE
            setBackgroundColor(0xDD000000.toInt())
            clipToPadding = false
            setPadding(0, dp(140), 0, 0)   // sonuçlar arama kutusundan 5 satır aşağıda başlar
            adapter = resultsAdapter
            setOnItemClickListener { _, _, p, _ ->
                if (p in rows.indices) {
                    val act = rows[p].action
                    closeSearch()
                    act()
                }
            }
            setOnItemLongClickListener { _, v, p, _ ->
                val r = rows.getOrNull(p) ?: return@setOnItemLongClickListener false
                val k = r.key
                val lc = r.onLong
                when {
                    // Uygulama sonucu: ana ekrandaki gibi menü (kısayollar, Uygulama bilgisi, Kaldır)
                    k != null && apps.containsKey(k) -> { showMenu(k, v, null); true }
                    lc != null -> { closeSearch(); lc(); true }
                    else -> false
                }
            }
        }
        frame.addView(results, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        // EditText ilk odaklanabilir görünüm olduğu için kendiliğinden odak alıp klavyeyi çağırıyordu.
        root.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        root.isFocusableInTouchMode = true
        root.requestFocus()

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = updateResults(s?.toString().orEmpty())
        })
        search.setOnFocusChangeListener { _, has ->
            if (has && !askedContacts &&
                checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
            ) {
                askedContacts = true
                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 1)
            }
        }
        // Gönder / Enter: link ise link, uzun metin .txt, kısa metin not olarak Notlarım'a kaydeder
        search.setOnEditorActionListener { _, id, ev ->
            val enter = id == EditorInfo.IME_NULL && ev != null && ev.keyCode == android.view.KeyEvent.KEYCODE_ENTER
            if (id == EditorInfo.IME_ACTION_SEND || enter) {
                if (!enter || ev!!.action == android.view.KeyEvent.ACTION_DOWN) submitToLink()
                true
            } else false
        }
    }

    /** Arama kutusundaki metni Notlarım'a kaydeder; kural Store.submit'te (Notlarım ekranı ve Paylaş menüsüyle ortak). */
    private fun submitToLink() {
        val text = search.text.toString().trim()
        if (text.isEmpty()) return
        val root = Store.root(this)
        if (root == null) {
            toast(L("Tüm dosyalara erişim izni ver, sonra tekrar dene", "Grant All files access, then try again"))
            if (!Store.openAccessSettings(this)) requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 5)
            return
        }
        closeSearch()
        Thread {
            val ok = Store.submit(applicationContext, root, text)
            main.post { if (!isDestroyed) toast(if (ok) L("Eklendi", "Added") else L("Eklenemedi", "Could not add")) }
        }.start()
    }

    /** Arama kutusunda "24 Salı" gibi bugünün gün ve ayın kaçı olduğunu gösterir (yazmaya başlayınca kaybolur). */
    private fun todayHint(): String =
        SimpleDateFormat("EEEE", Locale.getDefault()).format(Date())

    /** Ayın günü (1-31) */
    private fun dayNumber(): String =
        SimpleDateFormat("d", Locale.getDefault()).format(Date())

    /** Paylaşım simgesinin içine ayın gününü çizer. Açıkken yeşil, kapalıyken beyaz. */
    private class DayDrawable(private val text: String, private val on: Boolean) : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (on) 0xFF4CE08A.toInt() else Color.WHITE
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        override fun draw(c: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            paint.textSize = b.height() * 0.78f
            val w = paint.measureText(text)
            val maxW = b.width() * 0.96f
            if (w > maxW) paint.textSize = paint.textSize * maxW / w
            val y = b.exactCenterY() - (paint.descent() + paint.ascent()) / 2f
            c.drawText(text, b.exactCenterX(), y, paint)
        }
        override fun setAlpha(a: Int) { paint.alpha = a }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun updateDateHint() {
        if (::search.isInitialized) search.hint = todayHint()
        updateQsBtn()
    }

    // Gece yarısı gün değişince veya saat/saat dilimi değişince ipucunu yeniler
    private val dateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) = updateDateHint()
    }

    private fun closeSearch() {
        search.setText("")
        search.clearFocus()
        (getSystemService(InputMethodManager::class.java)).hideSoftInputFromWindow(search.windowToken, 0)
        grid.requestFocus()
    }

    private fun openDefaultLauncherSettings() {
        val tries = listOf(
            Settings.ACTION_HOME_SETTINGS,
            Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            Settings.ACTION_SETTINGS
        )
        for (a in tries) {
            try { startActivity(Intent(a)); return } catch (e: Exception) { }
        }
    }

    // ---------- Hızlı Paylaş ----------
    /** Son açma/kapama zamanı. Servis başlarken/dururken (port, ön plan bildirimi) arka arkaya dokunmak sorun çıkardığı için bekleme uygulanır. */
    private var qsLastToggle = 0L

    /** Durum: kullanıcının tercihi (anında güncellenir). Servisin kendi bayrağı asenkron olduğu için dokunuş kararında kullanılmaz. */
    private fun qsOn() = ReceiverService.enabled(this)

    private fun updateQsBtn() {
        if (!::qsBtn.isInitialized) return
        // Simgede ayın günü yazar; kapalıyken beyaz, açıkken yeşil
        qsBtn.setImageDrawable(DayDrawable(dayNumber(), qsOn()))
    }

    /** Dokunuş: açıksa kapatır, kapalıysa açar. Önceki işlemin üzerinden QS_COOLDOWN_MS geçmeden yeni işlem yapılmaz. */
    private fun toggleQuickShare() {
        val now = SystemClock.elapsedRealtime()
        if (now - qsLastToggle < QS_COOLDOWN_MS) { toast(L("Lütfen birkaç saniye bekleyin", "Please wait a few seconds")); return }
        if (qsOn()) quickShareOff() else quickShareOn()
    }

    /** Alıcıyı açar (izin eksikse önce izin ekranı açılır, izin verilince alıcı kendiliğinden başlar). */
    private fun quickShareOn() {
        if (!ReceiverService.ready(this)) {
            try { startActivity(Intent(this, QsPermActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: Exception) { toast(L("Hızlı Paylaş açılamadı", "Could not start Quick Share")) }
            return
        }
        try {
            qsLastToggle = SystemClock.elapsedRealtime()
            ReceiverService.start(this)
            updateQsBtn()
            toast(L("Hızlı Paylaş açık", "Quick Share on"))
        } catch (e: Exception) {
            ReceiverService.stop(this)
            updateQsBtn()
            toast(L("Hızlı Paylaş açılamadı", "Could not start Quick Share"))
        }
    }

    private var sendPopup: SendPopup? = null

    /** Basılı tutunca: düğmenin altında açık cihazlar listesi; cihaza dokun → dosya seç → durum satırları. */
    private fun openSendPopup() {
        val p = sendPopup ?: SendPopup(this, { qsBtn }, REQ_SEND).also { sendPopup = it }
        p.show()
    }

    /** İkinci dokunuşta alıcıyı kapatır. */
    private fun quickShareOff() {
        qsLastToggle = SystemClock.elapsedRealtime()
        ReceiverService.stop(this)
        updateQsBtn()
        toast(L("Hızlı Paylaş kapalı", "Quick Share off"))
    }

    /** Eski sürümde Paylaş menüsüne cihaz adlarıyla eklenen dinamik kısayolları bir kereliğine siler. */
    private fun cleanOldShareTargets() {
        if (prefs.getBoolean("dyn_cleaned", false)) return
        worker.execute {
            try {
                getSystemService(ShortcutManager::class.java)?.removeAllDynamicShortcuts()
                prefs.edit().putBoolean("dyn_cleaned", true).apply()
            } catch (e: Exception) { }
        }
    }

    private fun setEditMode(on: Boolean) {
        if (editMode == on) return
        editMode = on
        (actionBtn.background as GradientDrawable).setColor(if (on) ACTIVE_RED else IDLE_BG)   // düzenleme modu göstergesi: klasör düğmesi kırmızı
        actionBtn.setImageResource(if (on) R.drawable.ic_folder_add else R.drawable.ic_menu_folder)
    }

    // ---------- Dosya sunucusu ----------
    /** Kalem simgesine basılı tutunca: açıksa kapatır; kapalıysa izin varsa açar. */
    private fun toggleFileServer() {
        if (!FileServerService.running && !Store.hasAccess(this)) {
            toast(L("Tüm dosyalara erişim izni gerekli", "All files access permission required"))
            if (!Store.openAccessSettings(this)) requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_SEND)
            return
        }
        if (!FileServerService.running && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)   // adres bildirimde görünür
        FileServerService.toggle(this)
    }

    /** Sunucu açıkken kalem simgesi mavi; durum değişince yeşil onay (açıldı/kapandı) ya da kırmızı çarpı (açılamadı). */
    private fun updateFsBtn() {
        if (!::notesBtn.isInitialized) return
        val on = FileServerService.running
        if (on) notesBtn.setColorFilter(FS_BLUE) else notesBtn.clearColorFilter()
        if (FileServerService.failed) { FileServerService.failed = false; Notice.show(this, L("Dosya sunucusu açılamadı", "Could not start file server"), false, true) }
        else if (on != fsShown) Notice.show(this, if (on) L("Dosya sunucusu açık", "File server on") else L("Dosya sunucusu kapalı", "File server off"), false, false)
        fsShown = on
    }

    private fun showSettingsMenu(anchor: View) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            background = GradientDrawable().apply { setColor(0xFF2A2A2A.toInt()); cornerRadius = dp(14).toFloat() }
        }
        val pw = PopupWindow(ScrollView(this).apply { addView(box) },
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        pw.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        pw.isOutsideTouchable = true
        pw.elevation = dp(8).toFloat()

        val sel = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, sel, true)
        // Sadece ikon: yazı yok, erişilebilirlik için contentDescription var
        fun row(label: String, icon: Int, color: Int = Color.WHITE, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
            box.addView(ImageView(this).apply {
                setImageDrawable(getDrawable(icon)!!.mutate().apply { setTint(color) })
                contentDescription = label
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(13), dp(9), dp(13), dp(9))
                if (sel.resourceId != 0) setBackgroundResource(sel.resourceId)
                setOnClickListener { pw.dismiss(); onClick() }
                if (onLong != null) setOnLongClickListener { pw.dismiss(); onLong(); true }
            }, LinearLayout.LayoutParams(dp(50), dp(40)))
        }

        // En üstte düzenleme modu (açıksa kırmızı; dokununca kapanır), sonra Varsayılan uygulamalar kısayolu; sonra diğerleri
        row(if (editMode) L("Düzenleme modunu kapat", "Exit edit mode") else L("Düzenleme modu", "Edit mode"), R.drawable.ic_menu_edit_mode,
            if (editMode) MENU_ACTIVE else Color.WHITE) { setEditMode(!editMode) }
        row(L("Varsayılan uygulamalar", "Default apps"), R.drawable.ic_menu_default_apps) { safeStart(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }

        box.addView(View(this).apply { setBackgroundColor(0x33FFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(3); bottomMargin = dp(3); marginStart = dp(10); marginEnd = dp(10)
            })

        row(L("Link klasörünün konumu", "Link folder location"), R.drawable.ic_menu_link_folder) { pickLinkFolder() }
        row(L("Düzeni yedekle", "Back up layout"), R.drawable.ic_menu_backup) { backupLayout() }
        row(L("Düzeni geri al", "Restore layout"), R.drawable.ic_menu_restore) { confirmRestore() }
        row(L("Ayarlar", "Settings"), R.drawable.ic_settings) { safeStart(Intent(Settings.ACTION_SETTINGS)) }


        pw.showAsDropDown(anchor, 0, dp(4), Gravity.END)
    }

    // ---------- Link klasörü konumu ----------
    /** Sistemin klasör seçicisi açılır; seçilen klasör yeni Link klasörü olur (içerik taşınmaz). */
    private fun pickLinkFolder() {
        if (!Store.hasAccess(this)) { toast(L("Tüm dosyalara erişim izni gerekli", "All files access permission required")); return }
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_LINKDIR) }
        catch (e: Exception) { toast(L("Klasör seçici açılamadı", "Could not open folder picker")) }
    }

    /** Seçilen klasör (ağaç Uri'si) dahili depolamadaysa ana dizine göre yolunu kaydeder. */
    private fun onLinkFolderPicked(uri: Uri) {
        val id = try { android.provider.DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { null }
        val rel = if (id != null && id.startsWith("primary:")) id.removePrefix("primary:").trim('/') else null
        when {
            rel == null -> toast(L("Yalnızca dahili depolamadaki klasörler seçilebilir", "Only folders in internal storage can be selected"))
            rel.isEmpty() -> toast(L("Bir klasör seçin", "Select a folder"))
            else -> { Store.setCustomRel(rel); Store.root(this); ReceiverService.restartIfOn(this); toast(L("Link klasörü: /$rel", "Link folder: /$rel")) }
        }
    }

    // ---------- Düzen yedekleme / geri yükleme ----------
    /** Tek sabit dosya: <ana dizin>/Link/myl-duzen.json. Kaydet her seferinde bu dosyanın üzerine yazar. */
    private fun layoutFile(): java.io.File = java.io.File(Store.dataDir(), LAYOUT_FILE)

    /** Yerleşim düzenini (sıra, klasörler, kısayollar) tek dokunuşla Link klasöründeki sabit dosyaya yazar (üzerine yazar). */
    private fun backupLayout() {
        try {
            val fo = JSONObject()
            for ((k, f) in folders) fo.put(k, JSONObject().put("n", f.name).put("c", JSONArray(f.children)))
            val so = JSONObject()
            for ((k, sc) in shortcuts) so.put(k, JSONObject().put("p", sc.pkg).put("i", sc.id).put("l", sc.label))
            val json = JSONObject()
                .put("myl", 1)
                .put("order", JSONArray(order))
                .put("folders", fo)
                .put("shortcuts", so)
                .put("linkDir", Store.customRel())
                .put("filesPins", JSONArray(
                    (getSharedPreferences("files", 0).getString("hpins", "") ?: "").split("\n").filter { it.isNotEmpty() }))
                .toString(2)
            if (Store.root(this) == null) { toast(L("Düzen kaydedilemedi: Tüm dosyalara erişim izni gerekli", "Could not save layout: All files access required")); return }
            val f = layoutFile()
            val tmp = java.io.File(f.parentFile, "$LAYOUT_FILE.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(f)) { f.writeText(json, Charsets.UTF_8); tmp.delete() }
            toast(L("Düzen kaydedildi", "Layout saved"))
        } catch (e: Exception) {
            toast(L("Düzen kaydedilemedi", "Could not save layout"))
        }
    }

    /** Galeriden görsel seç, ardından kırpma ekranını aç. */
    private fun pickWallpaper() {
        val i = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        try { startActivityForResult(i, REQ_WALLPAPER) } catch (e: Exception) { toast(L("Görsel seçici açılamadı", "Could not open image picker")) }
    }

    /** Tek dokunuşla geri alma: Link klasöründeki kayıtlı düzen dosyası doğrudan uygulanır. */
    private fun confirmRestore() {
        if (!Store.hasAccess(this)) { toast(L("Düzen geri alınamadı: Tüm dosyalara erişim izni gerekli", "Could not restore layout: All files access required")); return }
        val f = layoutFile()
        if (!f.isFile) { toast(L("Kayıtlı düzen yok (önce kaydet)", "No saved layout (back up first)")); return }
        try { applyLayoutJson(f.readText(Charsets.UTF_8)) } catch (e: Exception) { toast(L("Düzen dosyası okunamadı", "Could not read layout file")) }
    }

    /** Yeni kurulumdan sonra (kayıtlı düzen yokken) Link klasöründeki düzeni bir kereliğine kendiliğinden geri yükler. */
    private fun tryAutoRestore() {
        if (!prefs.getBoolean("restore_pending", false) || !loadedOnce || !Store.hasAccess(this)) return
        prefs.edit().remove("restore_pending").apply()
        val f = layoutFile()
        if (f.isFile) try { applyLayoutJson(f.readText(Charsets.UTF_8)) } catch (e: Exception) { }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == github.idrisokys.myl.common.FirstSetup.REQ_HOME) return
        if (req == REQ_LINKDIR) { if (res == RESULT_OK) data?.data?.let { onLinkFolderPicked(it) }; return }
        if (req == REQ_SEND) { sendPopup?.onPicked(if (res == RESULT_OK) data else null); return }
        if (req == REQ_WALLPAPER) {
            if (res != RESULT_OK) return
            val img = data?.data ?: return
            startActivity(
                Intent(this, CropWallpaperActivity::class.java)
                    .setData(img)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
            return
        }
        return
    }

    /** Düzen JSON'unu uygular (el ile geri alma ve yeni kurulumdaki otomatik geri yükleme ortak kullanır). */
    private fun applyLayoutJson(text: String) {
        try {
            val o = JSONObject(text)
            if (!o.has("order") || !o.has("folders") || !o.has("shortcuts")) { toast(L("Geçersiz düzen dosyası", "Invalid layout file")); return }
            val ord = ArrayList<String>()
            o.getJSONArray("order").let { a -> for (i in 0 until a.length()) ord.add(a.getString(i)) }
            val fol = LinkedHashMap<String, Folder>()
            o.getJSONObject("folders").let { fo ->
                for (k in fo.keys()) {
                    val f = fo.getJSONObject(k)
                    val ch = f.getJSONArray("c")
                    val l = mutableListOf<String>()
                    for (i in 0 until ch.length()) l.add(ch.getString(i))
                    fol[k] = Folder(f.getString("n"), l)
                }
            }
            val scs = LinkedHashMap<String, Sc>()
            o.getJSONObject("shortcuts").let { so ->
                for (k in so.keys()) {
                    val x = so.getJSONObject(k)
                    scs[k] = Sc(x.getString("p"), x.getString("i"), x.getString("l"))
                }
            }
            if (o.has("linkDir")) Store.setCustomRel(o.optString("linkDir", ""))
            ReceiverService.restartIfOn(this)
            // Dosyalarım ana ekranındaki iğneli öğeler (eski yedeklerde yoksa mevcut iğneler korunur)
            if (o.has("filesPins")) {
                val fp = o.getJSONArray("filesPins")
                val pl = ArrayList<String>()
                for (i in 0 until fp.length()) pl.add(fp.getString(i))
                getSharedPreferences("files", 0).edit().putString("hpins", pl.joinToString("\n")).apply()
            }
            folderDialog?.dismiss()
            order.clear(); order.addAll(ord)
            folders.clear(); folders.putAll(fol)
            shortcuts.clear(); shortcuts.putAll(scs)
            // Kısayolların asıl sahibi sistemdir: yeni kurulumda eski sabitlemeler (pin) kaybolmuş olur.
            // Hâlâ var olan kısayolları yeniden sabitle ve kaçının bulunabildiğini say.
            var found = 0
            for ((pkg, list) in scs.values.groupBy { it.pkg }) {
                try {
                    val existing = shortcutsOf(pkg, pinnedOnly = true).map { it.id }
                    launcherApps.pinShortcuts(pkg, (existing + list.map { it.id }).distinct(), me)
                } catch (e: Exception) { }
                try {
                    var qf = ShortcutQuery.FLAG_MATCH_PINNED or ShortcutQuery.FLAG_MATCH_DYNAMIC or
                        ShortcutQuery.FLAG_MATCH_MANIFEST
                    if (Build.VERSION.SDK_INT >= 30) qf = qf or ShortcutQuery.FLAG_MATCH_CACHED
                    val q = ShortcutQuery().setPackage(pkg).setShortcutIds(list.map { it.id }).setQueryFlags(qf)
                    found += launcherApps.getShortcuts(q, me)?.size ?: 0
                } catch (e: Exception) { }
            }
            persistAndRefresh()   // yüklü olmayan uygulamalar ayıklanır, yeniler sona eklenir
            startReload()         // geri yüklenen kısayolların simgeleri hazırlanır
            toast(if (scs.isEmpty()) L("Düzen geri yüklendi", "Layout restored")
                  else L("Düzen geri yüklendi · kısayol: $found/${scs.size} bulundu", "Layout restored · shortcuts: $found/${scs.size} found"))
        } catch (e: Exception) {
            toast(L("Geçersiz düzen dosyası", "Invalid layout file"))
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast(L("Tarayıcı açılamadı", "Could not open browser"))
        }
        closeSearch()
    }

    /** Play Store uygulamasında arar; yüklü değilse tarayıcıda Play Store web aramasını açar. */
    private fun openPlayStore(q: String) {
        val enc = Uri.encode(q)
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$enc&c=apps"))
                    .setPackage("com.android.vending")
            )
            closeSearch()
        } catch (e: Exception) {
            openUrl("https://play.google.com/store/search?q=$enc&c=apps")
        }
    }

    // ---------- Notlarım (eski adıyla LinkCepte): artık aynı uygulamanın içinde ----------
    /** Notlarım'ı açar; [query] verilirse sonuçları doğrudan gösterir. */
    private fun openNotes(query: String? = null) {
        val i = Intent(this, NotesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (query != null) i.putExtra(EXTRA_QUERY, query)
        try {
            startActivity(i)
            closeSearch()
        } catch (e: Exception) {
            toast(L("Notlarım açılamadı", "Could not open My Notes"))
        }
    }

    /** Varsayılan kamera uygulamasını açar (sonuç beklemez, izin gerekmez). */
    private fun openCamera() {
        for (action in listOf(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, MediaStore.ACTION_IMAGE_CAPTURE)) {
            try {
                startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) { /* sıradakini dene */ }
        }
        toast(L("Kamera açılamadı", "Could not open camera"))
    }

    /** Galerim bölümünü açar. */
    private fun openGallery() {
        try {
            startActivity(
                Intent(this, github.idrisokys.myl.gallery.GalleryActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast(L("Galerim açılamadı", "Could not open My Gallery"))
        }
    }

    /** Klasör simgesine dokununca: Dosyalarım bölümünü açar. */
    private fun openFiles() {
        try {
            startActivity(Intent(this, github.idrisokys.myl.files.FilesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            toast(L("Dosyalarım açılamadı", "Could not open My Files"))
        }
    }

    private fun safeStart(i: Intent) {
        try { startActivity(i) } catch (e: Exception) { toast(L("Açılamadı", "Could not open")) }
    }

    private fun toast(s: String) = Notice.show(this, s, false)

    // ---------- Arama ----------
    /** Türkçe karakterleri sadeleştirir: "Işık" ile "isik" birbirini bulur. */
    private fun fold(s: String): String {
        val low = s.lowercase(trLocale)
        val sb = StringBuilder(low.length)
        for (ch in low) {
            sb.append(
                when (ch) {
                    'ı' -> 'i'; 'ö' -> 'o'; 'ü' -> 'u'; 'ş' -> 's'; 'ç' -> 'c'; 'ğ' -> 'g'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun updateResults(q0: String) {
        val q = q0.trim()
        val gen = ++searchGen
        if (q.isEmpty()) {
            curContacts = emptyList()
            results.visibility = View.GONE
            return
        }
        // Uygulamalar anında gelir; kişi ve Notlarım sorguları arka planda yapılıp sonra eklenir.
        curContacts = emptyList()
        showRows(q, emptyList())
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            searchExec.execute {
                if (gen != searchGen) return@execute
                // Hızlı yazarken her harfte kişi veritabanını sorgulama: kısa bekle, hâlâ güncelse sorgula.
                try { Thread.sleep(120) } catch (e: InterruptedException) { return@execute }
                if (gen != searchGen) return@execute
                val found = findContacts(q)
                main.post {
                    if (gen == searchGen && !isDestroyed && found.isNotEmpty()) { curContacts = found; showRows(q, found) }
                }
            }
        }
    }

    private fun showRows(q: String, contacts: List<Row>) {
        rows.clear()
        rows.addAll(contacts.take(MAX_CONTACTS))
        val fq = fold(q)
        val matches = ArrayList<String>()
        for (k in apps.keys) {
            val n = normLabels[k] ?: continue
            if (n.contains(fq)) matches.add(k)
        }
        matches.sortWith(compareBy<String>({ normLabels[it]?.startsWith(fq) != true }, { normLabels[it] ?: "" }))
        for (k in matches.take(MAX_APPS)) {
            val label = labels[k] ?: continue
            rows.add(Row(label, L("Uygulama", "App"), iconCache[k], key = k) { launch(k) })
        }
        val enc = Uri.encode(q)
        // Tek satır: solda aranan metin, sağda Google · Yandex · Play Store · Notlarım düğmeleri
        rows.add(Row(q, null, null, web = WebActions(
            google = { openUrl("https://www.google.com/search?q=$enc") },
            yandex = { openUrl("https://yandex.com/search/?text=$enc") },
            play = { openPlayStore(q) },
            notes = { openNotes(q) }   // yazılanı Notlarım uygulamasında arar
        )) {})
        // Yanlış dokunmayı önlemek için her sonucun altına dokunulmaz boş satır
        val withGaps = ArrayList<Row>(rows.size * 2)
        for (r in rows) { withGaps.add(r); withGaps.add(Row("", null, null, spacer = true) {}) }
        rows.clear()
        rows.addAll(withGaps)
        resultsAdapter.notifyDataSetChanged()
        results.visibility = View.VISIBLE
    }

    /** Arka plan thread'inde çalışır. */
    private fun findContacts(q: String): List<Row> {
        val out = mutableListOf<Row>()
        try {
            val name = ContactsContract.Contacts.DISPLAY_NAME_PRIMARY
            val esc = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, name),
                "$name LIKE ? ESCAPE '\\'", arrayOf("%$esc%"),
                "$name COLLATE LOCALIZED ASC LIMIT $MAX_CONTACTS"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val nm = c.getString(1) ?: continue
                    // Dokun: telefon araması. Basılı tut: WhatsApp sohbeti.
                    out.add(Row(nm, L("Kişi", "Contact"), null, onLong = { openWhatsAppChat(id, nm) }) { callContact(id, nm) })
                }
            }
        } catch (e: Exception) { }
        return out
    }

    /** Kişinin telefon numaralarını (tekrarsız) verir; varsayılan numara başta. */
    private fun phonesOf(contactId: Long): List<String> {
        val list = LinkedHashMap<String, String>()   // sadeleştirilmiş -> gösterilen
        try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
                ),
                "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?", arrayOf(contactId.toString()),
                "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val n = c.getString(0)?.trim().orEmpty()
                    if (n.isNotEmpty()) list.putIfAbsent(n.filter { it.isDigit() || it == '+' }, n)
                }
            }
        } catch (e: Exception) { }
        return list.values.toList()
    }

    private fun callContact(contactId: Long, name: String) {
        val nums = phonesOf(contactId)
        when {
            nums.isEmpty() -> toast(L("$name için numara yok", "No number for $name"))
            nums.size == 1 -> placeCall(nums[0])
            else -> AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(nums.toTypedArray()) { _, i -> placeCall(nums[i]) }
                .show()
        }
    }

    private fun placeCall(number: String) {
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            startCall(number)
        } else {
            pendingCallNumber = number
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), REQ_CALL)
        }
    }

    private fun startCall(number: String) {
        try {
            startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)))
        } catch (e: Exception) { dial(number) }
    }

    /** İzin verilmezse arama yerine çevirici açılır. */
    private fun dial(number: String) {
        try {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
        } catch (e: Exception) { toast(L("Aranamadı", "Could not call")) }
    }

    /** Rehberdeki WhatsApp (veya WhatsApp Business) sohbet kaydını açar. */
    private fun openWhatsAppChat(contactId: Long, name: String) {
        val mimes = listOf(WA_CHAT to WA_PKG, WA_BIZ_CHAT to WA_BIZ_PKG)
        try {
            for ((mime, pkg) in mimes) {
                contentResolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    arrayOf(ContactsContract.Data._ID),
                    "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                    arrayOf(contactId.toString(), mime), null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val uri = ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, c.getLong(0))
                        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).setPackage(pkg))
                        return
                    }
                }
            }
            toast(L("$name için WhatsApp bulunamadı", "WhatsApp not found for $name"))
        } catch (e: Exception) {
            toast(L("WhatsApp açılamadı", "Could not open WhatsApp"))
        }
    }

    private companion object {
        const val REQ_CALL = 2
        const val LAYOUT_FILE = "myl-duzen.json"   // <ana dizin>/Link içinde sabit ad: kaydet hep bunun üzerine yazar
        const val REQ_WALLPAPER = 4
        const val REQ_SEND = 5
        const val REFRESH_MIN_MS = 400L            // refreshWindow art arda (onResume + odak) iki kez çalışmasın
        const val REQ_LINKDIR = 6
        const val REQ_NOTIF = 7
        const val MAX_CONTACTS = 2  // kişi ve uygulamalardan en fazla 2 sonuç
        const val MAX_APPS = 2
        const val ACTIVE_RED = 0xCC8B0000.toInt()   // koyu kırmızı: düzenleme modu ve Hızlı Paylaş açıkken
        const val IDLE_BG = 0x00000000
        const val FS_BLUE = 0xFF2F8CFF.toInt()      // dosya sunucusu açıkken kalem simgesi
        const val MENU_ACTIVE = 0xFFFF5252.toInt()  // menüde açık olan mod simgesi (koyu menü zemininde okunur kırmızı)
        const val QS_COOLDOWN_MS = 2000L   // Hızlı Paylaş açma/kapama arası en az bekleme
        const val WA_PKG = "com.whatsapp"
        const val WA_BIZ_PKG = "com.whatsapp.w4b"
        const val WA_CHAT = "vnd.android.cursor.item/vnd.com.whatsapp.profile"
        const val WA_BIZ_CHAT = "vnd.android.cursor.item/vnd.com.whatsapp.w4b.profile"
    }

    private class RowHolder(val icon: ImageView, val title: TextView, val sub: TextView) {
        val placeholder = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x44FFFFFF)
        }
    }

    /** Aranan metin solda; sağda Google · Yandex · Play Store · Notlarım düğmeleri (üstteki ikonlarla aynı boyut ve yuvarlak biçim). */
    private fun webRow(): LinearLayout {
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        line.addView(TextView(this).apply {
            textSize = 23f; setTextColor(Color.WHITE)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun btn(res: Int, desc: String) = ImageView(this).apply {
            setImageResource(res)
            contentDescription = desc
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)   // koyu sonuç listesinde görünsün diye üstteki ikonlardan biraz açık zemin
            }
        }
        for ((res, desc) in listOf(
            R.drawable.ic_search_google to L("Google'da ara", "Search on Google"),
            R.drawable.ic_search_yandex to L("Yandex'te ara", "Search on Yandex"),
            R.drawable.ic_search_play to L("Play Store'da ara", "Search on Play Store"),
            R.drawable.ic_search_notes to L("Notlarım'da ara", "Search in My Notes")
        )) line.addView(btn(res, desc), LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(8) })
        return line
    }

    private val resultsAdapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 3
        override fun getItemViewType(p: Int) = if (rows[p].spacer) 1 else if (rows[p].web != null) 2 else 0
        override fun areAllItemsEnabled() = false
        override fun isEnabled(p: Int) = !rows[p].spacer && rows[p].web == null   // web satırında yalnızca düğmeler tıklanır
        override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
            if (rows[p].spacer) {
                return cv ?: View(this@MainActivity).apply {
                    layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12))
                }
            }
            val web = rows[p].web
            if (web != null) {
                val line = (cv as? LinearLayout) ?: webRow()
                (line.getChildAt(0) as TextView).text = rows[p].title
                line.getChildAt(1).setOnClickListener { web.google() }
                line.getChildAt(2).setOnClickListener { web.yandex() }
                line.getChildAt(3).setOnClickListener { web.play() }
                line.getChildAt(4).setOnClickListener { web.notes() }
                return line
            }
            val h: RowHolder
            val v: View
            if (cv == null) {
                val line = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(4), dp(16), dp(4))
                }
                val iv = ImageView(this@MainActivity)
                line.addView(iv, LinearLayout.LayoutParams(dp(40), dp(40)))
                val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                val title = TextView(this@MainActivity).apply {
                    textSize = 23f; setTextColor(Color.WHITE)
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                }
                val sub = TextView(this@MainActivity).apply {
                    textSize = 15f; setTextColor(0xAAFFFFFF.toInt())
                }
                col.addView(title)
                col.addView(sub)
                line.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
                h = RowHolder(iv, title, sub)
                line.tag = h
                v = line
            } else {
                v = cv
                h = cv.tag as RowHolder
            }
            val r = rows[p]
            if (r.icon != null) h.icon.setImageBitmap(r.icon) else h.icon.setImageDrawable(h.placeholder)
            h.title.text = r.title
            if (r.sub != null) { h.sub.text = r.sub; h.sub.visibility = View.VISIBLE } else h.sub.visibility = View.GONE
            return v
        }
    }

    // ---------- Izgara adaptörü ----------
    private fun newCell(): Triple<LinearLayout, ImageView, TextView> {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(10), dp(2), dp(6))
        }
        val iv = ImageView(this)
        cell.addView(iv, LinearLayout.LayoutParams(dp(56), dp(56)))
        val tv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 1f, 0xAA000000.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        cell.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        return Triple(cell, iv, tv)
    }

    inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        inner class VH(val cell: LinearLayout, val icon: ImageView, val label: TextView) : RecyclerView.ViewHolder(cell)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val (cell, iv, tv) = newCell()
            cell.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            val h = VH(cell, iv, tv)
            // Dinleyiciler bir kez kurulur; bind'da yeniden nesne üretilmez.
            cell.setOnClickListener {
                val p = h.bindingAdapterPosition
                if (p >= 0 && p < shownKeys.size) onTap(shownKeys[p])
            }
            // Uzun basıp bırakınca "tıklama" sayılmasın (menü yerine uygulama açılıyordu)
            cell.setOnLongClickListener {
                val p = h.bindingAdapterPosition
                if (!editMode && p >= 0 && p < shownKeys.size) showMenu(shownKeys[p], cell, null)
                true
            }
            return h
        }

        override fun getItemCount() = shownKeys.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val k = shownKeys[position]
            h.label.text = labelFor(k)
            setIcon(h.icon, k)
        }
    }

    private fun setIcon(iv: ImageView, k: String) {
        if (k.startsWith("folder:")) {
            val f = folders[k]
            iv.setImageDrawable(FolderDrawable(f?.let { byLabel(it.children) }?.take(4)?.map { iconCache[it] }.orEmpty(), iconPx))
        } else {
            iv.setImageBitmap(iconCache[k])
        }
    }

    /** Sırayı ekrana yansıtır; yalnızca gerçekten değişen hücreler güncellenir. */
    private fun refreshGrid() {
        val newKeys = order.toList()
        val newSigs = newKeys.map { sigFor(it) }
        val oldKeys = shownKeys
        val oldSigs = shownSigs
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldKeys.size
            override fun getNewListSize() = newKeys.size
            override fun areItemsTheSame(o: Int, n: Int) = oldKeys[o] == newKeys[n]
            override fun areContentsTheSame(o: Int, n: Int) = oldSigs[o] == newSigs[n]
        }, false)
        shownKeys = newKeys
        shownSigs = newSigs
        diff.dispatchUpdatesTo(gridAdapter)
    }

    private fun sigFor(k: String): String = when {
        k.startsWith("folder:") -> {
            val f = folders[k]
            "F" + (f?.name ?: "") + "|" + (f?.children?.take(4)?.joinToString(",") { sigFor(it) } ?: "")
        }
        else -> labelFor(k) + "|" + System.identityHashCode(iconCache[k])
    }

    private fun onTap(key: String) {
        if (key.startsWith("folder:")) openFolder(key)
        else if (!editMode) launch(key)   // düzenleme modunda uygulama açılmaz
    }

    // ---------- Sürükle-bırak: yer değiştirme ----------
    // Hedefin ORTASINA getirince mavi halka: sürüklenen simge ile hedef yer değiştirir.
    // Hedefin KENARINA (iki simge arasına) getirince mavi çubuk: simge o iki simgenin arasına girer.
    // (Klasör oluşturmak/klasöre eklemek için üstteki klasör düğmesi kullanılır.)
    private var hintView: View? = null
    private var hintInsert = false
    private var hintBefore = false
    private val hintBar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF38BDF8.toInt() }
    private val hintRect = RectF()
    private val hintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x3338BDF8 }
    private val hintRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt(); style = Paint.Style.STROKE
    }

    /** Sürüklenen öğenin merkezinin altındaki (kendisi hariç) hücreyi bulur. */
    private fun findTarget(rv: RecyclerView, exclude: View, x: Float, y: Float): View? {
        for (i in rv.childCount - 1 downTo 0) {
            val c = rv.getChildAt(i)
            if (c === exclude) continue
            if (x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return c
        }
        return null
    }

    private fun updateHint(rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float) {
        val iv = vh.itemView
        val pos = vh.bindingAdapterPosition
        val cx = iv.left + iv.width / 2f + dX
        val cy = iv.top + iv.height / 2f + dY
        val t = if (pos >= 0) findTarget(rv, iv, cx, cy) else null
        val tp = if (t != null) rv.getChildAdapterPosition(t) else -1
        if (t == null || tp < 0 || tp >= shownKeys.size || tp == pos) { hintView = null; return }
        hintView = t
        hintInsert = isEdgeDrop(t, cx, cy)
        hintBefore = isBeforeSide(t, cx)
    }

    /**
     * Bırakılan nokta hedefin listede ÖNCEKİ tarafında mı? Izgaranın GERÇEK çizim yönüne bakar:
     * RTL'de sağ taraf = hedefin önü, LTR'de sol taraf = hedefin önü.
     * (Çubuğun çizildiği taraf ile simgenin gideceği taraf hep aynı kalsın diye tek yerden hesaplanır.)
     */
    private fun isBeforeSide(t: View, cx: Float): Boolean {
        val rightHalf = cx > t.left + t.width / 2f
        return if (grid.layoutDirection == View.LAYOUT_DIRECTION_RTL) rightHalf else !rightHalf
    }

    /** Hedefin merkezinden yeterince uzakta (kenar/arası) bırakılıyorsa araya girme sayılır. */
    private fun isEdgeDrop(t: View, cx: Float, cy: Float): Boolean {
        val tcx = t.left + t.width / 2f
        val tcy = t.top + t.height / 2f
        return hypot(cx - tcx, cy - tcy) > t.width * 0.3f
    }

    private fun drawHint(c: Canvas) {
        val t = hintView ?: return
        if (hintInsert) {
            val rtl = grid.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val barAtRight = if (rtl) hintBefore else !hintBefore
            val x = if (barAtRight) t.right - dp(1).toFloat() else t.left + dp(1).toFloat()
            val half = dp(3).toFloat()
            hintRect.set(x - half, t.top + dp(8).toFloat(), x + half, t.bottom - dp(8).toFloat())
            c.drawRoundRect(hintRect, half, half, hintBar)
            return
        }
        val r = dp(18).toFloat()
        hintRect.set(t.left + dp(2).toFloat(), t.top + dp(2).toFloat(), t.right - dp(2).toFloat(), t.bottom - dp(2).toFloat())
        hintRing.strokeWidth = dp(2) + dp(1) / 2f
        c.drawRoundRect(hintRect, r, r, hintFill)
        c.drawRoundRect(hintRect, r, r, hintRing)
    }

    private val touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
        var dx = 0f
        var dy = 0f

        override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder) =
            makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0)

        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder) = false
        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
        override fun isLongPressDragEnabled() = editMode

        override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, state: Int) {
            super.onSelectedChanged(vh, state)
            if (state == ItemTouchHelper.ACTION_STATE_DRAG && vh != null) {
                dx = 0f; dy = 0f
                vh.itemView.animate().scaleX(1.15f).scaleY(1.15f).setDuration(100).start()
            }
        }

        override fun onChildDraw(c: Canvas, rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float, state: Int, active: Boolean) {
            if (state == ItemTouchHelper.ACTION_STATE_DRAG && active) {
                dx = dX; dy = dY
                updateHint(rv, vh, dX, dY)
                drawHint(c)   // simgelerin ALTINA çizilir
            }
            super.onChildDraw(c, rv, vh, dX, dY, state, active)
        }

        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh)
            vh.itemView.animate().cancel()
            vh.itemView.scaleX = 1f
            vh.itemView.scaleY = 1f
            hintView = null
            rv.invalidate()
            if (editMode) handleDrop(rv, vh, dx, dy)
            dx = 0f; dy = 0f
        }
    })

    private fun handleDrop(rv: RecyclerView, vh: RecyclerView.ViewHolder, dx: Float, dy: Float) {
        val pos = vh.bindingAdapterPosition
        if (pos < 0 || pos >= shownKeys.size) return
        val key = shownKeys[pos]
        // Düzenleme modunda kıpırdamadan bırakılırsa hiçbir şey yapma (menü yok)
        if (hypot(dx, dy) < dp(14)) return
        val cx = vh.itemView.left + vh.itemView.width / 2f + dx
        val cy = vh.itemView.top + vh.itemView.height / 2f + dy
        val target = rv.findChildViewUnder(cx, cy) ?: return
        val tp = rv.getChildAdapterPosition(target)
        if (tp < 0 || tp >= shownKeys.size || tp == pos) return
        val targetKey = shownKeys[tp]
        val insert = isEdgeDrop(target, cx, cy)
        val before = isBeforeSide(target, cx)
        // Değişiklik, RecyclerView kendi çizim/animasyon döngüsünden çıktıktan sonra uygulanır.
        rv.post { if (insert) insertNear(key, targetKey, before) else replaceAt(key, targetKey) }
    }

    /** Sürüklenen öğeyi hedefin hemen önüne/arkasına (iki öğenin arasına) yerleştirir. */
    private fun insertNear(drag: String, target: String, before: Boolean) {
        val from = order.indexOf(drag)
        if (from < 0 || !order.contains(target) || drag == target) return
        order.removeAt(from)
        val idx = order.indexOf(target)
        order.add(if (before) idx else idx + 1, drag)
        persistAndRefresh()
    }

    /** Sürüklenen öğe ile hedef birbirinin yerini alır (yer değiştirir). */
    private fun replaceAt(drag: String, target: String) {
        val from = order.indexOf(drag)
        val to = order.indexOf(target)
        if (from < 0 || to < 0 || drag == target) return
        order[from] = target
        order[to] = drag
        persistAndRefresh()
    }

    // ---------- Klasör seçici (düzenleme modundaki klasör düğmesi) ----------
    /** Seçilen uygulamaları yeni bir klasöre ya da var olan bir klasöre ekler. */
    private fun showFolderPicker() {
        val candidates = byLabel(order.filter { !it.startsWith("folder:") })   // alfabetik
        if (candidates.isEmpty()) { toast(L("Eklenecek uygulama yok", "No apps to add")); return }
        val checked = HashSet<String>()
        val folderKeys = folders.keys.toList()
        var target = -1   // -1 = yeni klasör, aksi halde folderKeys indeksi

        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xF0222222.toInt())
            }
        }
        box.addView(TextView(this).apply {
            text = L("Klasöre ekle", "Add to folder")
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        })

        // Hedef seçimi: "Yeni klasör" + var olan klasörler (yatay kaydırılır)
        val nameEdit = EditText(this).apply {
            setText(L("Klasör", "Folder"))
            setSingleLine()
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            hint = L("Klasör adı", "Folder name")
            textSize = 15f
            setSelectAllOnFocus(true)
        }
        val chips = ArrayList<TextView>()
        fun paintChips() {
            chips.forEachIndexed { i, tv ->
                (tv.background as GradientDrawable).setColor(if (i - 1 == target) 0xFFEC4899.toInt() else 0x33FFFFFF)
            }
            nameEdit.visibility = if (target == -1) View.VISIBLE else View.GONE
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chipNames = listOf(L("＋ Yeni klasör", "＋ New folder")) + folderKeys.map { folders[it]?.name ?: "" }
        chipNames.forEachIndexed { i, nm ->
            val tv = TextView(this).apply {
                text = nm
                textSize = 14f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat() }
                setOnClickListener { target = i - 1; paintChips() }
            }
            chips.add(tv)
            chipRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        box.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        })
        box.addView(nameEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        paintChips()

        // Uygulama listesi (çoklu seçim)
        val list = ListView(this)
        list.divider = null
        val adapter = object : BaseAdapter() {
            override fun getCount() = candidates.size
            override fun getItem(p: Int) = candidates[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
                val k = candidates[p]
                val line = (cv as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    addView(ImageView(this@MainActivity), LinearLayout.LayoutParams(dp(40), dp(40)))
                    addView(TextView(this@MainActivity).apply {
                        textSize = 16f; setTextColor(Color.WHITE)
                        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12); marginEnd = dp(12)
                    })
                    addView(TextView(this@MainActivity).apply {
                        textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                    }, LinearLayout.LayoutParams(dp(28), dp(28)))
                }
                (line.getChildAt(0) as ImageView).setImageBitmap(iconCache[k])
                (line.getChildAt(1) as TextView).text = labelFor(k)
                val mark = line.getChildAt(2) as TextView
                val on = k in checked
                mark.text = if (on) "✓" else ""
                mark.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (on) setColor(0xFFEC4899.toInt()) else { setColor(Color.TRANSPARENT); setStroke(dp(2), 0x88FFFFFF.toInt()) }
                }
                return line
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ ->
            val k = candidates[p]
            if (!checked.remove(k)) checked.add(k)
            adapter.notifyDataSetChanged()
        }
        box.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.45f).toInt()).apply {
            topMargin = dp(8)
        })

        // Düğmeler
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        btns.addView(TextView(this).apply {
            text = L("İptal", "Cancel"); textSize = 15f; setTextColor(0xCCFFFFFF.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { d.dismiss() }
        })
        btns.addView(TextView(this).apply {
            text = L("Ekle", "Add"); textSize = 15f; setTextColor(0xFFEC4899.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                val sel = order.filter { it in checked }   // ekrandaki sıra korunur
                if (sel.isEmpty()) { toast(L("Uygulama seç", "Select an app")); return@setOnClickListener }
                if (target == -1) {
                    if (sel.size < 2) { toast(L("Yeni klasör için en az 2 uygulama seç", "Select at least 2 apps for a new folder")); return@setOnClickListener }
                    val nm = nameEdit.text.toString().trim().ifEmpty { L("Klasör", "Folder") }
                    val id = "folder:" + UUID.randomUUID().toString().take(8)
                    val idx = order.indexOf(sel[0])
                    order.removeAll(sel.toSet())
                    order.add(idx.coerceIn(0, order.size), id)
                    folders[id] = Folder(nm, byLabel(sel).toMutableList())
                } else {
                    val f = folders[folderKeys[target]] ?: return@setOnClickListener
                    for (k in sel) if (!f.children.contains(k)) f.children.add(k)
                    val sorted = byLabel(f.children); f.children.clear(); f.children.addAll(sorted)
                    order.removeAll(sel.toSet())
                }
                d.dismiss()
                persistAndRefresh()
            }
        })
        box.addView(btns)

        d.setContentView(box)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        d.show()
    }

    // ---------- Menüler ----------
    private fun showMenu(key: String, anchor: View, fromFolder: String?) {
        val pm = PopupMenu(this, anchor)
        val menu = pm.menu
        when {
            key.startsWith("folder:") -> {
                menu.add(L("Yeniden adlandır", "Rename")).setOnMenuItemClickListener { rename(key); true }
                menu.add(L("Klasörü dağıt", "Dissolve folder")).setOnMenuItemClickListener { dissolve(key); true }
            }
            key.startsWith("sc:") -> {
                menu.add(L("Başlat", "Open")).setOnMenuItemClickListener { launch(key); true }
                menu.add(L("Ana ekrandan kaldır", "Remove from home screen")).setOnMenuItemClickListener { removeShortcut(key); true }
            }
            key.startsWith("app:") -> {
                val a = apps[key] ?: return
                val pkg = a.componentName.packageName
                for (si in shortcutsOf(pkg).take(8)) {
                    val t = si.shortLabel?.toString() ?: si.id
                    menu.add(t).setOnMenuItemClickListener { shortcutActions(si); true }
                }
                menu.add(L("Uygulama bilgisi", "App info")).setOnMenuItemClickListener {
                    safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
                    true
                }
                menu.add(L("Kaldır", "Uninstall")).setOnMenuItemClickListener {
                    safeStart(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
                    true
                }
            }
        }
        if (fromFolder != null) {
            menu.add(L("Klasörden çıkar", "Remove from folder")).setOnMenuItemClickListener { removeFromFolder(fromFolder, key); true }
        }
        pm.show()
    }

    private fun shortcutActions(si: ShortcutInfo) {
        AlertDialog.Builder(this)
            .setTitle(si.shortLabel?.toString() ?: si.id)
            .setItems(arrayOf(L("Başlat", "Open"), L("Ana ekrana ekle", "Add to home screen"))) { _, which ->
                if (which == 0) startShortcutInfo(si.`package`, si.id) else addShortcut(si, pin = true)
            }
            .show()
    }

    private fun rename(fk: String) {
        val f = folders[fk] ?: return
        val et = EditText(this).apply { setText(f.name); setSingleLine(); setSelection(f.name.length) }
        AlertDialog.Builder(this)
            .setTitle(L("Klasör adı", "Folder name"))
            .setView(et)
            .setPositiveButton(L("Tamam", "OK")) { _, _ ->
                val n = et.text.toString().trim()
                if (n.isNotEmpty()) f.name = n
                persistAndRefresh()
                if (folderDialog?.isShowing == true) { folderDialog?.dismiss(); openFolder(fk) }
            }
            .setNegativeButton(L("İptal", "Cancel"), null)
            .show()
    }

    private fun dissolve(fk: String) {
        val f = folders[fk] ?: return
        val idx = order.indexOf(fk)
        if (idx < 0) return
        order.removeAt(idx)
        order.addAll(idx, f.children)
        folders.remove(fk)
        persistAndRefresh()
    }

    private fun removeFromFolder(fk: String, key: String) {
        val f = folders[fk] ?: return
        f.children.remove(key)
        order.add(key)
        folderDialog?.dismiss()
        persistAndRefresh()   // içinde tek kalan klasörler de hemen dağıtılır
    }

    // ---------- Klasör penceresi ----------
    private fun openFolder(fk: String) {
        val f = folders[fk] ?: return
        folderDialog?.dismiss()
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(16), dp(12), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xEE222222.toInt())
            }
        }
        box.addView(TextView(this).apply {
            text = f.name
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
            setOnClickListener { rename(fk) }
        })
        val g = GridLayout(this).apply {
            columnCount = 4
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val cw = (resources.displayMetrics.widthPixels * 0.84f / 4).toInt()
        for (ck in byLabel(f.children)) {
            val (cell, iv, tv) = newCell()
            iv.setImageBitmap(iconCache[ck])
            tv.text = labelFor(ck)
            cell.setOnClickListener { if (!editMode) { d.dismiss(); launch(ck) } }
            cell.setOnLongClickListener { showMenu(ck, cell, fk); true }
            g.addView(cell, GridLayout.LayoutParams().apply { width = cw })
        }
        box.addView(g)
        d.setContentView(box)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.setOnDismissListener { if (folderDialog === d) folderDialog = null }
        folderDialog = d
        d.show()
    }

    // ---------- Başlatma ----------
    private fun launch(key: String) {
        try {
            when {
                key.startsWith("app:") -> {
                    val a = apps[key] ?: return
                    if (a.componentName.className == MainActivity::class.java.name) openDefaultLauncherSettings()
                    else if (a.tv) startActivity(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                            .setComponent(a.componentName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    )
                    else launcherApps.startMainActivity(a.componentName, me, null, null)
                }
                key.startsWith("sc:") -> {
                    val s = shortcuts[key] ?: return
                    startShortcutInfo(s.pkg, s.id)
                }
            }
        } catch (e: Exception) {
            toast(L("Açılamadı", "Could not open"))
        }
    }

    private fun startShortcutInfo(pkg: String, id: String) {
        try {
            launcherApps.startShortcut(pkg, id, null, null, me)
        } catch (e: Exception) {
            toast(L("Kısayol açılamadı", "Could not open shortcut"))
        }
    }

    // ---------- Kısayollar ----------
    private fun shortcutsOf(pkg: String, pinnedOnly: Boolean = false): List<ShortcutInfo> = try {
        var flags = ShortcutQuery.FLAG_MATCH_PINNED
        if (!pinnedOnly) {
            flags = flags or ShortcutQuery.FLAG_MATCH_DYNAMIC or ShortcutQuery.FLAG_MATCH_MANIFEST
            if (Build.VERSION.SDK_INT >= 30) flags = flags or ShortcutQuery.FLAG_MATCH_CACHED
        }
        val q = ShortcutQuery().setPackage(pkg).setQueryFlags(flags)
        launcherApps.getShortcuts(q, me)?.filter { it.isEnabled } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun addShortcut(si: ShortcutInfo, pin: Boolean) {
        val pkg = si.`package`
        val key = "sc:$pkg/${si.id}"
        if (shortcuts.containsKey(key)) { toast(L("Zaten ekli", "Already added")); return }
        shortcuts[key] = Sc(pkg, si.id, si.shortLabel?.toString() ?: si.id)
        order.add(key)
        // Tek bir simge: ana thread'de hemen hazırlanır
        try {
            val d = launcherApps.getShortcutIconDrawable(si, 0)
                ?: launcherApps.getActivityList(pkg, me).firstOrNull()?.getBadgedIcon(0)
            if (d != null) iconCache[key] = renderScIcon(pkg, d, iconPx)
        } catch (e: Exception) { }
        if (pin) {
            try {
                val pinned = shortcutsOf(pkg, pinnedOnly = true).map { it.id }
                launcherApps.pinShortcuts(pkg, (pinned + si.id).distinct(), me)
            } catch (e: Exception) { }
        }
        persistAndRefresh()
        grid.post { grid.smoothScrollToPosition((order.size - 1).coerceAtLeast(0)) }
        toast(L("Ana ekrana eklendi", "Added to home screen"))
    }

    private fun removeShortcut(key: String) {
        val s = shortcuts.remove(key) ?: return
        order.remove(key)
        folders.values.forEach { it.children.remove(key) }
        try {
            val keep = shortcutsOf(s.pkg, pinnedOnly = true).map { it.id }.filter { it != s.id }
            launcherApps.pinShortcuts(s.pkg, keep, me)
        } catch (e: Exception) { }
        iconCache.remove(key)
        persistAndRefresh()
    }

    // ---------- Kalıcı veri ----------
    private fun loadPrefs() {
        order.clear(); folders.clear(); shortcuts.clear()
        try {
            prefs.getString("order", null)?.let { s ->
                val a = JSONArray(s)
                for (i in 0 until a.length()) order.add(a.getString(i))
            }
            prefs.getString("folders", null)?.let { s ->
                val o = JSONObject(s)
                for (k in o.keys()) {
                    val f = o.getJSONObject(k)
                    val ch = f.getJSONArray("c")
                    val l = mutableListOf<String>()
                    for (i in 0 until ch.length()) l.add(ch.getString(i))
                    folders[k] = Folder(f.getString("n"), l)
                }
            }
            prefs.getString("shortcuts", null)?.let { s ->
                val o = JSONObject(s)
                for (k in o.keys()) {
                    val x = o.getJSONObject(k)
                    shortcuts[k] = Sc(x.getString("p"), x.getString("i"), x.getString("l"))
                }
            }
        } catch (e: Exception) { }
    }

    private fun savePrefs() {
        val fo = JSONObject()
        for ((k, f) in folders) fo.put(k, JSONObject().put("n", f.name).put("c", JSONArray(f.children)))
        val so = JSONObject()
        for ((k, s) in shortcuts) so.put(k, JSONObject().put("p", s.pkg).put("i", s.id).put("l", s.label))
        prefs.edit()
            .putString("order", JSONArray(order).toString())
            .putString("folders", fo.toString())
            .putString("shortcuts", so.toString())
            .apply()
    }

    private fun persistAndRefresh() {
        prefs.edit().remove("restore_pending").apply()   // kullanıcı düzene dokundu: kendiliğinden geri yükleme artık yapılmaz
        normalize()
        savePrefs()
        refreshGrid()
    }

    private fun isValid(k: String) = when {
        k.startsWith("app:") -> apps.containsKey(k)
        k.startsWith("sc:") -> shortcuts.containsKey(k)
        else -> false
    }

    // ---------- Uygulama listesini yükleme (arka plan) ----------
    /**
     * Yüklü uygulamaları ve henüz önbellekte olmayan simgeleri ARKA PLANDA hazırlar,
     * sonucu ana thread'e tek seferde teslim eder. Ana thread hiç bloklanmaz.
     */
    private fun startReload() {
        if (loading) { pendingReload = true; return }
        loading = true
        val known = HashSet(iconCache.keys)
        val knownLabels = HashMap(labels)
        // Değişmeyen uygulamaların adı tekrar okunmaz (her ana ekran dönüşünde yüzlerce kaynak sorgusu yapılmasın).
        val reuseAll = !dirtyAll
        val dirty = HashSet(dirtyPkgs)
        dirtyAll = false; dirtyPkgs.clear()
        fun labelOf(k: String, pkg: String, load: () -> String): String {
            if (reuseAll && pkg !in dirty) knownLabels[k]?.let { if (it.isNotEmpty()) return it }
            return load()
        }
        val scs = shortcuts.values.toList()
        val size = iconPx
        worker.execute {
            var snap: Snapshot? = null
            try {
                val entries = ArrayList<AppEntry>()
                launcherApps.getActivityList(null, me)?.forEach { a ->
                    val k = "app:" + a.componentName.flattenToString()
                    val l = labelOf(k, a.componentName.packageName) { try { a.label.toString() } catch (e: Exception) { "" } }
                    entries.add(AppEntry(a.componentName, l, a, null, false))
                }
                // Android TV uygulamaları (yalnızca LEANBACK_LAUNCHER girişi olanlar) LauncherApps'te çıkmaz;
                // PackageManager'dan ayrıca eklenir. Normal girişi zaten listede olan paketler tekrarlanmaz.
                try {
                    val have = entries.mapTo(HashSet()) { it.componentName.packageName }
                    val tvIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    for (ri in packageManager.queryIntentActivities(tvIntent, 0)) {
                        val ai = ri.activityInfo ?: continue
                        if (!ai.exported && ai.packageName != packageName) continue
                        if (!have.add(ai.packageName)) continue
                        val cn = ComponentName(ai.packageName, ai.name)
                        val l = labelOf("app:" + cn.flattenToString(), ai.packageName) { try { ri.loadLabel(packageManager).toString() } catch (e: Exception) { "" } }
                        entries.add(AppEntry(cn, l, null, ri, true))
                    }
                } catch (e: Exception) { }
                // Sistem geçici olarak boş liste dönerse (kilit açılırken vb.) düzeni silmemek için yok say.
                if (entries.isNotEmpty()) {
                    val map = LinkedHashMap<String, AppEntry>(entries.size * 2)
                    val lbls = HashMap<String, String>(entries.size * 2)
                    val norms = HashMap<String, String>(entries.size * 2)
                    val todo = ArrayList<Pair<String, AppEntry>>()
                    for (a in entries) {
                        val k = "app:" + a.componentName.flattenToString()
                        val dup = map.containsKey(k)
                        map[k] = a
                        if (dup) continue
                        // Ad sadeleştirme burada (arka planda) yapılır; ana thread'de kaynak okunmaz.
                        lbls[k] = a.label
                        norms[k] = fold(a.label)
                        if (k !in known) todo.add(k to a)
                    }
                    val icons = HashMap<String, Bitmap>()
                    if (todo.size > 8) {
                        // Çok simge varsa (ilk açılış) çekirdeklere paylaştır
                        val futures = todo.map { (k, a) ->
                            iconPool.submit(Callable<Pair<String, Bitmap>?> {
                                try { a.icon(packageManager)?.let { k to renderIcon(it, size) } } catch (e: Exception) { null }
                            })
                        }
                        for (f in futures) {
                            try { f.get()?.let { icons[it.first] = it.second } } catch (e: Exception) { }
                        }
                    } else {
                        for ((k, a) in todo) {
                            try { a.icon(packageManager)?.let { icons[k] = renderIcon(it, size) } } catch (e: Exception) { }
                        }
                    }
                    for (s in scs) {
                        val k = "sc:${s.pkg}/${s.id}"
                        if (k !in known) {
                            try { scIcon(s)?.let { icons[k] = renderScIcon(s.pkg, it, size) } } catch (e: Exception) { }
                        }
                    }
                    // Hiçbir şey değişmediyse (en sık durum: ana ekrana dönüş) ana thread'e hiç iş yükleme.
                    if (icons.isNotEmpty() || lbls != knownLabels) {
                        snap = Snapshot(map, lbls, norms, icons)
                    }
                }
            } catch (e: Throwable) { }   // bellek hatası dahil: "loading" bayrağı her durumda sıfırlansın
            val result = snap
            main.post {
                loading = false
                lastReloadAt = SystemClock.elapsedRealtime()
                if (!isDestroyed) {
                    if (result != null) applySnapshot(result)
                    if (pendingReload) { pendingReload = false; startReload() }
                }
            }
        }
    }

    private fun applySnapshot(s: Snapshot) {
        apps.clear()
        apps.putAll(s.apps)
        iconCache.putAll(s.newIcons)
        labels.clear()
        labels.putAll(s.labels)
        normLabels.clear()
        normLabels.putAll(s.norms)
        // Artık var olmayan öğelerin simgelerini bellekten at
        iconCache.keys.removeAll { !apps.containsKey(it) && !shortcuts.containsKey(it) }
        val changed = normalize()
        if (changed) savePrefs()
        refreshGrid()
        if (search.text.isNotEmpty()) updateResults(search.text.toString())
        loadedOnce = true
        tryAutoRestore()
        pendingPinIntent?.let { pendingPinIntent = null; handleIntent(it) }
    }

    /**
     * Sırayı ve klasörleri gerçek duruma göre düzeltir. Yeni uygulamalar listenin SONUNA (alfabetik) eklenir.
     * Bir şey değiştiyse true döner.
     */
    private fun normalize(): Boolean {
        if (apps.isEmpty()) return false   // liste henüz yüklenmediyse sırayı bozma
        var changed = false
        for (f in folders.values) if (f.children.removeAll { !isValid(it) }) changed = true
        for (fk in folders.keys.toList()) {
            val f = folders[fk] ?: continue
            if (f.children.size <= 1) {
                val idx = order.indexOf(fk)
                if (idx >= 0) {
                    order.removeAt(idx)
                    if (f.children.size == 1) order.add(idx, f.children[0])
                }
                folders.remove(fk)
                changed = true
            }
        }
        val inFolder = HashSet<String>()
        for (f in folders.values) inFolder.addAll(f.children)
        val res = LinkedHashSet<String>()
        for (k in order) {
            when {
                k.startsWith("folder:") -> if (folders.containsKey(k)) res.add(k)
                k in inFolder -> {}
                isValid(k) -> res.add(k)
            }
        }
        val missing = apps.keys
            .filter { it !in res && it !in inFolder }
            .map { it to collator.getCollationKey(labels[it] ?: "") }
            .sortedBy { it.second }
            .map { it.first }
        res.addAll(missing)
        val newOrder = res.toList()
        if (newOrder != order) {
            order.clear()
            order.addAll(newOrder)
            changed = true
        }
        return changed
    }

    // ---------- Etiket / ikon ----------
    private fun labelFor(k: String): String = when {
        k.startsWith("app:") -> labels[k] ?: ""
        k.startsWith("sc:") -> shortcuts[k]?.label ?: ""
        k.startsWith("folder:") -> folders[k]?.name ?: ""
        else -> ""
    }

    /** Anahtarları görünen adlarına göre alfabetik (Türkçe) sıralar. */
    private fun byLabel(keys: Collection<String>): List<String> =
        keys.sortedWith { x, y -> collator.compare(labelFor(x), labelFor(y)) }

    /** Arka plan thread'inde de çağrılabilir. */
    private fun scIcon(s: Sc): Drawable? {
        try {
            var qf = ShortcutQuery.FLAG_MATCH_PINNED or ShortcutQuery.FLAG_MATCH_DYNAMIC or
                ShortcutQuery.FLAG_MATCH_MANIFEST
            if (Build.VERSION.SDK_INT >= 30) qf = qf or ShortcutQuery.FLAG_MATCH_CACHED
            val q = ShortcutQuery().setPackage(s.pkg).setShortcutIds(listOf(s.id)).setQueryFlags(qf)
            val l = launcherApps.getShortcuts(q, me)
            if (!l.isNullOrEmpty()) {
                val d = launcherApps.getShortcutIconDrawable(l[0], 0)
                if (d != null) return d
            }
        } catch (e: Exception) { }
        return launcherApps.getActivityList(s.pkg, me).firstOrNull()?.getBadgedIcon(0)
    }

    /**
     * Kısayol simgesi. MyL'nin kendi kısayolları (Uygulamalar, Galerim, Dosyalarım, Notlarım) beyaz çizgi simgedir;
     * duvar kağıdında kaybolmasın diye koyu yarı saydam yuvarlak zemin üzerine çizilir.
     */
    private fun renderScIcon(pkg: String, d: Drawable, size: Int): Bitmap {
        if (pkg != packageName) return renderIcon(d, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawCircle(size / 2f, size / 2f, size / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() })
        val pad = (size * 0.26f).toInt()
        d.setBounds(pad, pad, size - pad, size - pad)
        d.draw(c)
        return bmp
    }

    /** Simgeyi bir kez hedef boyutta bitmap'e çizer; sonrasında kaydırma sırasında hiç vektör/adaptive çizimi yapılmaz. */
    private fun renderIcon(d: Drawable, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(c)
        return bmp
    }
}

/** Klasör simgesi: yarı saydam yuvarlak zemin üzerinde en çok 4 mini simge. */
class FolderDrawable(icons: List<Bitmap?>, private val sizePx: Int) : Drawable() {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val minis: List<Bitmap?> = icons.take(4)
    private val rect = RectF()
    private val dst = RectF()

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        canvas.drawRoundRect(rect, w * 0.28f, w * 0.28f, bg)
        val pad = w * 0.12f
        val cell = (w - pad * 3) / 2f
        minis.forEachIndexed { i, bmp ->
            if (bmp == null) return@forEachIndexed
            val col = i % 2
            val row = i / 2
            val l = b.left + pad + col * (cell + pad)
            val t = b.top + pad + row * (cell + pad)
            dst.set(l, t, l + cell, t + cell)
            canvas.drawBitmap(bmp, null, dst, bmpPaint)
        }
    }

    override fun setAlpha(alpha: Int) { bg.alpha = alpha; bmpPaint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { bg.colorFilter = cf; bmpPaint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
