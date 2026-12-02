package github.idrisokys.myl.qs

import android.content.Context
import android.os.SystemClock
import github.idrisokys.myl.L
import github.idrisokys.myl.Native
import github.idrisokys.myl.Store
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/*
 * Link / Download klasörü eşitleme: Hızlı Paylaş'ın TCP/mDNS altyapısını kullanır; Hızlı Paylaş penceresindeki (SendPopup)
 * ⇄ simgesinden başlatılır. Mac uygulaması da aynı uç noktaları sunar. Ağ ve disk işi Rust'tadır (libmylnative).
 *
 * Düzen (mod yok, silme yok): her cihaz yalnızca KENDİ dosyalarını gönderir; karşı cihazda bu dosyalar bu cihazın adını
 * taşıyan klasöre (<ad>/…) yazılır. Karşıdakilerin dosyaları da bizde onların adlı klasörüne gelir. Hiçbir şey silinmez,
 * taşınmaz ya da üzerine yazılmaz (yalnızca kendi adlı klasördeki aynı yol, değişiklik tarihi yeniyse güncellenir).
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

    private fun reachable(p: Peer): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(p.host, p.port), 1500) }; true
    } catch (e: Exception) { false }

    /**
     * Ağı tek seferlik tarar ve gerçekten açık (bağlanılabilen) cihazları döndürür. Arka plan iş parçacığında çağrılmalı.
     * Hızlı Paylaş servisi açık olsa da kendi aramasını yapar (liste her seferinde sıfırdan kurulur).
     */
    fun scan(c: Context): List<Peer> {
        Identity.init(c)
        Peers.clear()
        val disc = try { Discovery(c).also { it.browse() } } catch (e: Exception) { null }
        try {
            val t0 = SystemClock.uptimeMillis(); var found = -1L
            while (true) {
                val now = SystemClock.uptimeMillis()
                if (found < 0 && Peers.list().isNotEmpty()) found = now
                if (found >= 0 && now - found >= 1000) break
                if (found < 0 && now - t0 >= 3500) break
                Thread.sleep(150)
            }
            val cand = Peers.list()
            val ok = java.util.concurrent.ConcurrentLinkedQueue<Peer>()
            cand.map { p -> kotlin.concurrent.thread(isDaemon = true) { if (reachable(p)) ok.add(p) else Peers.del(p.svc) } }
                .forEach { it.join(2500) }
            return cand.filter { it in ok }
        } finally { try { disc?.stop() } catch (e: Exception) { } }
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
}
