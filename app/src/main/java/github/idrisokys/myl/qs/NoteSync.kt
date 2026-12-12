package github.idrisokys.myl.qs

import android.content.Context
import github.idrisokys.myl.L
import github.idrisokys.myl.Native
import github.idrisokys.myl.Store
import java.io.File

/*
 * Link / Download klasörü eşitleme: Hızlı Paylaş'ın TCP/mDNS altyapısını kullanır; Hızlı Paylaş penceresindeki (SendPopup)
 * ⇄ simgesinden başlatılır. Mac uygulaması da aynı uç noktaları sunar. Ağ ve disk işi Rust'tadır (libmylnative).
 *
 * Düzen (mod yok; aynalama): her cihaz yalnızca KENDİ dosyalarını gönderir; karşı cihazda bu dosyalar bu cihazın adını
 * taşıyan klasöre (<ad>/…) yazılır. Karşıdakilerin dosyaları da bizde onların adlı klasörüne gelir. Bu cihazda silinen öğe,
 * karşıdaki bu cihaz adlı klasörden de silinir; karşının silmeleri bu cihazı etkilemez.
 */
object NoteSync {
    class Result(
        var peers: Int = 0, var sent: Int = 0, var got: Int = 0,
        val errors: MutableList<String> = mutableListOf(), var error: String? = null
    ) {
        fun message(): String = when {
            error != null -> L("Eşitleme hatası: $error", "Sync error: $error")
            peers == 0 -> L("Açık cihaz bulunamadı", "No open device found")
            else -> {
                val base = L("Eşitlendi: $peers cihaz, $sent gönderildi, $got alındı", "Synced: $peers device(s), $sent sent, $got received")
                if (errors.isEmpty()) base else base + "\n" + errors.first()
            }
        }
    }

    private fun root(download: Boolean): File =
        if (download) android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS) else Store.dataDir()

    /** Tek cihazı Rust ile eşitler. Bağlanılamazsa mDNS'ten yeniden çözüp bir kez daha dener. */
    private fun syncPeer(c: Context, p0: Peer, download: Boolean, res: Result) {
        if (!rustable(p0)) { res.errors.add("${p0.name}: " + L("yerel kütüphane gerekli", "native library required")); return }
        fun once(p: Peer) = Native.sync(Identity.name, root(download), download, listOf(p.name to hostPort(p)))
        var out = once(p0)
        if (out == null) { res.errors.add("${p0.name}: " + L("yerel kütüphane gerekli", "native library required")); return }
        if (out.peers == 0) {
            val np = try { reresolve(c, p0) } catch (e: Exception) { null }
            if (np != null && rustable(np) && (np.host != p0.host || np.port != p0.port)) {
                Peers.put(np.svc, np)
                out = once(np) ?: return
            }
        }
        if (out.peers == 0) Peers.del(p0.svc)
        res.peers += out.peers; res.sent += out.sent; res.got += out.got
        res.errors.addAll(out.errors)
    }

    /** Seçilen cihazlarla eşitler. Arka plan iş parçacığında çağrılmalı (ağ + disk). */
    fun run(c: Context, targets: List<Peer>, download: Boolean = false): Result {
        val res = Result()
        if (!Store.hasAccess(c)) { res.error = L("depolama izni yok", "no storage permission"); return res }
        if (targets.isEmpty()) { res.error = L("cihaz seçilmedi", "no device selected"); return res }
        Identity.init(c)
        // Eşitleme her cihazın ana dizinindeki Link klasörü üzerinden yürür; klasör yoksa (eski QuickShare/Link dahil) hazırlanır.
        if (Store.root(c) == null) { res.error = L("Link klasörü hazırlanamadı", "Could not prepare the Link folder"); return res }
        if (download) root(true).mkdirs()
        Hold.acquire(c)
        try {
            Native.setLang()
            for (p0 in targets) {
                try { syncPeer(c, p0, download, res) } catch (e: Exception) {
                    Peers.del(p0.svc)
                    res.errors.add("${p0.name}: ${e.message ?: L("bağlantı hatası", "connection error")}")
                }
            }
        } finally { Hold.release() }
        return res
    }

    private val autoRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var autoLast = 0L

    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var pending: Runnable? = null

    /** Bu cihazda not değişince: art arda değişiklikler birleştirilir, tarama sürüyorsa bitmesi beklenir (değişiklik kaçmaz). */
    @Synchronized
    fun changed(c: Context) {
        val app = c.applicationContext
        if (!ReceiverService.enabled(app)) return
        pending?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (autoRunning.get()) { handler.postDelayed(this, 2000); return }
                autoLast = 0L
                autoScan(app)
            }
        }
        pending = r
        handler.postDelayed(r, 1500)
    }

    /**
     * Otomatik eşitleme KURALI: Hızlı Paylaş açıkken (servis başlayınca, ağ bağlantısı gelince/değişince ve not değişince) cihaz taraması
     * yapılır ve bulunan açık cihazlarla eşitlenir. Eşitleme yalnızca yeni/değişen dosyaları gönderir/alır; fark yoksa
     * sessiz kalır. Aynı anda tek tarama çalışır; art arda tetiklemeler 20 sn içinde birleştirilir.
     * Arka plan iş parçacığında çalışır; çağıran beklemez.
     */
    fun autoScan(c: Context) {
        val app = c.applicationContext
        val now = android.os.SystemClock.elapsedRealtime()
        if (autoLast != 0L && now - autoLast < 20_000) return
        if (!autoRunning.compareAndSet(false, true)) return
        autoLast = now
        kotlin.concurrent.thread(isDaemon = true, name = "qs-autosync") {
            var disc: Discovery? = null
            try {
                if (!ReceiverService.enabled(app)) return@thread
                if (!Store.hasAccess(app) || Store.root(app) == null) { android.util.Log.w("QS", "otomatik eşitleme: depolama izni/Link klasörü yok"); return@thread }
                Identity.init(app)
                disc = Discovery(app).also { it.browse() }
                // Ağ telefon açılışında geç gelebilir: hiç cihaz çıkmazsa 10 sn'ye kadar beklenir.
                val t0 = android.os.SystemClock.uptimeMillis(); var found = -1L
                while (true) {
                    val t = android.os.SystemClock.uptimeMillis()
                    if (found < 0 && Peers.list().isNotEmpty()) found = t
                    if (found >= 0 && t - found >= 2000) break        // ilk cihazdan sonra diğerlerine süre tanı
                    if (found < 0 && t - t0 >= 10_000) break
                    Thread.sleep(150)
                }
                try { disc?.stop() } catch (e: Exception) { }
                disc = null
                val cand = Peers.list()
                android.util.Log.d("QS", "otomatik eşitleme: ${cand.size} cihaz bulundu")
                if (cand.isEmpty()) return@thread
                // Bayat kayıtları ele: her cihaza kısa bir bağlantı denemesi (paralel)
                val ok = java.util.concurrent.ConcurrentLinkedQueue<Peer>()
                cand.map { p -> kotlin.concurrent.thread(isDaemon = true) {
                    val up = try { java.net.Socket().use { it.connect(java.net.InetSocketAddress(p.host, p.port), 2000) }; true } catch (e: Exception) { false }
                    if (up) ok.add(p) else Peers.del(p.svc)
                } }.forEach { try { it.join(3000) } catch (e: InterruptedException) { } }
                val alive = cand.filter { it in ok }
                if (alive.isEmpty()) return@thread
                val r = run(app, alive)
                android.util.Log.d("QS", "otomatik eşitleme: ${r.message()}")
                // Sessiz: yalnızca bir şey aktarıldıysa ya da hata olduysa kısa mesaj
                if (r.error != null || r.errors.isNotEmpty() || r.sent + r.got > 0) Bus.set(r.message())
            } catch (e: Exception) {
                android.util.Log.w("QS", "otomatik eşitleme hatası", e)
            } finally {
                try { disc?.stop() } catch (e: Exception) { }
                autoRunning.set(false)
            }
        }
    }
}
