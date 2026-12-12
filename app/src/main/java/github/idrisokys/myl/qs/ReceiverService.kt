package github.idrisokys.myl.qs

import github.idrisokys.myl.L

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import github.idrisokys.myl.R
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Arka planda dinler (yalnızca ana ekrandaki Hızlı Paylaş düğmesi açıkken). Gönderimler de burada (tek iş parçacığında,
 * sırayla) yapılır; paylaş ekranı hemen kapanabilir.
 *
 * Bildirim özelliği yoktur: ilerleme, "Durdur" düğmesi, "Dosya geldi" bildirimi kaldırıldı. Android arka plan servisi için
 * zorunlu kıldığı tek bildirim en düşük öncelikte, yazısız ve sessiz tutulur (bildirim izni de istenmez/verilmezse hiç görünmez).
 * Durum mesajları ana ekranda şeffaf yazı olarak gösterilir ([eventListener]).
 */
class ReceiverService : Service() {
    private var rx: Receiver? = null
    private var disc: Discovery? = null
    private val io = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null   // ağ gelince/değişince otomatik eşitleme

    companion object {
        @Volatile var running = false
        /** Alıcı açılıp kapanınca (ana ekrandaki düğmenin rengi için) çağrılır; ana thread'e dönmek dinleyenin işi. */
        @Volatile var stateListener: (() -> Unit)? = null
        /** "Dosya alındı", "Dosya gönderildi" ve hata mesajları; ana thread'e dönmek dinleyenin işi. */
        @Volatile var eventListener: ((String) -> Unit)? = null
        /** Gönderim durumu: 0 = sürüyor, 1 = tamamlandı, 2 = hata. Yalnızca Paylaş penceresi açıkken doludur; boşsa [eventListener] kullanılır. */
        @Volatile var sendListener: ((Int, String) -> Unit)? = null
        const val ACTION_SEND = "github.idrisokys.myl.qs.SEND"
        const val ACTION_RESTART = "github.idrisokys.myl.qs.RESTART"

        private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("qs_cfg", 0)
        /** Hızlı Paylaş açık mı? Varsayılan KAPALI: kullanıcı düğmeye dokunmadan hiçbir şey dinlenmez. */
        fun enabled(c: Context) = prefs(c).getBoolean("on", false)

        /** Dosya yazma izni verilmiş mi? */
        fun ready(c: Context): Boolean = SaveDir.direct(c)

        fun start(c: Context) {
            prefs(c).edit().putBoolean("on", true).apply()
            c.startForegroundService(Intent(c, ReceiverService::class.java))
        }

        /** Link klasörü konumu değişince çağrılır: Hızlı Paylaş AÇIKSA alıcı yeni konumla yeniden başlar (kapalıysa hiçbir şey yapmaz). */
        fun restartIfOn(c: Context) {
            if (!enabled(c) || !running) return
            c.startForegroundService(Intent(c, ReceiverService::class.java).setAction(ACTION_RESTART))
        }

        fun stop(c: Context) {
            prefs(c).edit().putBoolean("on", false).apply()
            c.stopService(Intent(c, ReceiverService::class.java))
        }
    }

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        // Önce ön plan bildirimi: startForegroundService sonrası 5 sn içinde startForeground çağrılmazsa sistem uygulamayı çökertir.
        // Zorunlu minimum: sessiz, en düşük öncelikli, yazısız bildirim
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("qs_run", L("Hızlı Paylaş", "Quick Share"), NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null); enableVibration(false); setShowBadge(false)
            })
        val n = Notification.Builder(this, "qs_run").setSmallIcon(R.drawable.ic_qs_tile).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        running = true
        stateListener?.invoke()
        // Alıcı ve ağda duyuru YALNIZCA Hızlı Paylaş açıkken başlar. Servis salt gönderim için açıldıysa dinlenmez
        // (enabled() sözleşmesi: kullanıcı düğmeye dokunmadan hiçbir şey dinlenmez).
        try { Identity.init(this) } catch (e: Exception) { }   // gönderim de kimliği kullanır
        if (enabled(this)) startReceiver()
    }

    /** Alıcıyı + duyuruyu başlatır (zaten çalışıyorsa bir şey yapmaz). Hata olursa tercih kapatılır ve servis durur. */
    private fun startReceiver() {
        if (rx != null) return
        try {
            Identity.init(this)
            rx = Receiver(this).also { it.start() }
            // Yalnızca kendini duyurur (kayıt). Çevredeki cihazları sürekli aramak (mDNS sorguları) pil harcar;
            // gönderirken Paylaş penceresi / eşitleme kendi tek seferlik taramasını yapar.
            disc = Discovery(this).also { it.register(rx!!.port) }
            watchNetwork()   // ağ bağlantısı gelince (açılışta hemen dahil) cihaz taraması + eşitleme
            NoteSync.autoScan(this)
        } catch (e: Exception) {
            // Port/ağ hatası: tercih kapatılır, servis düzgünce durur (düğme "kapalı" görünür)
            prefs(this).edit().putBoolean("on", false).apply()
            stopSelf()
        }
    }

    /** Wi-Fi/ağ bağlanınca ya da değişince otomatik tarama + eşitleme tetikler (NoteSync.autoScan kendi içinde birleştirir). */
    private fun watchNetwork() {
        if (netCb != null) return
        try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: android.net.Network) {
                    // Ağ yeni geldi: servislerin yayına geçmesi için kısa bekleyip tara
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (rx != null) NoteSync.autoScan(this@ReceiverService) }, 2500)
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) { }
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        // Sistem servisi yeniden başlatınca intent null gelir. Hızlı Paylaş kapalıysa ve bekleyen gönderim yoksa
        // servis alıcı olarak açık kalmasın.
        val it = i ?: run {
            if (!enabled(this) && pending.get() == 0) { stopSelf(); return START_NOT_STICKY }
            return START_STICKY
        }
        // Link klasörü değişti: sunucu eski konumla başlamıştı, alıcıyı + duyuruyu kapatıp yeni Store.dataDir() ile yeniden başlat
        if (it.action == ACTION_RESTART && enabled(this)) {
            try { disc?.stop() } catch (e: Exception) { }
            try { rx?.stop() } catch (e: Exception) { }
            disc = null; rx = null
        }
        // Servis salt gönderim için açılmıştı, sonra kullanıcı Hızlı Paylaş'ı açtı: alıcıyı şimdi başlat
        if (enabled(this)) startReceiver()
        if (it.action == ACTION_SEND) {
            val cd = it.clipData
            val uris = (0 until (cd?.itemCount ?: 0)).mapNotNull { n -> cd?.getItemAt(n)?.uri }
            val only = it.getStringExtra("only")
            val link = it.getBooleanExtra("link", false)
            if (uris.isNotEmpty()) {
                pending.incrementAndGet()
                io.execute {
                    try { Sender.run(this, only, uris, link) }
                    finally {
                        // Hızlı Paylaş kapalıysa (yalnızca gönderim için açılmış servis), gönderim bitince servis de kapanır.
                        if (pending.decrementAndGet() == 0 && !enabled(this)) stopSelf()
                    }
                }
            }
        }
        if (!enabled(this) && pending.get() == 0) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        stateListener?.invoke()
        io.shutdown()
        try { netCb?.let { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (e: Exception) { }
        netCb = null
        try { disc?.stop() } catch (e: Exception) { }
        try { rx?.stop() } catch (e: Exception) { }
        super.onDestroy()
    }
}
