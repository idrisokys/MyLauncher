package github.idrisokys.myl.fileserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import github.idrisokys.myl.R
import github.idrisokys.myl.Store
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Salt-okunur dosya sunucusu (GET/HEAD/PROPFIND). Yalnızca ana ekrandaki kalem simgesine basılı tutunca açılır/kapanır.
 * Paylaşılan kök: <ana dizin>/server (yoksa oluşturulur), port 8080. Adres, ön plan bildiriminin başlığında görünür.
 */
class FileServerService : Service() {
    companion object {
        @Volatile var running = false
        /** Başlatma başarısız oldu (ör. port dolu); dinleyen okuyunca sıfırlar. */
        @Volatile var failed = false
        /** Sunucu açılıp kapanınca (kalem simgesinin rengi için) çağrılır; ana thread'e dönmek dinleyenin işi. */
        @Volatile var stateListener: (() -> Unit)? = null

        private const val CHANNEL = "fs_run"
        private const val NOTIF_ID = 2   // ReceiverService 1'i kullanıyor

        /** Açıksa kapatır; kapalıysa açar (tüm dosyalara erişim izni çağıranda kontrol edilir). */
        fun toggle(c: Context) {
            val i = Intent(c, FileServerService::class.java)
            if (running) c.stopService(i)
            else if (Store.hasAccess(c)) c.startForegroundService(i)
        }
    }

    private var server: FileServer? = null
    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        // startForegroundService sonrası 5 sn içinde startForeground şart: ilk iş bu.
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Dosya sunucusu", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIF_ID, Notification.Builder(this, CHANNEL)
            .setContentTitle("http://${ip()}:8080")
            .setSmallIcon(R.drawable.ic_file_server)
            .setOngoing(true)
            .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (server != null) return START_NOT_STICKY   // çift dokunuşta ikinci sunucu açılmaz
        try {
            val root = File(Environment.getExternalStorageDirectory(), "server").also { it.mkdirs() }
            server = FileServer(root).also { it.start() }
        } catch (e: Exception) {
            failed = true
            stopSelf()
            return START_NOT_STICKY
        }
        cpu = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myl:fs-cpu").apply { acquire() }
        wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "myl:fs-wifi").apply { acquire() }
        running = true
        stateListener?.invoke()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        server?.stop()
        server = null
        if (cpu?.isHeld == true) cpu?.release()
        if (wifi?.isHeld == true) wifi?.release()
        stateListener?.invoke()
        super.onDestroy()
    }

    // Önce wlan arayüzü; arayüz listesi null dönerse veya hata olursa "?".
    private fun ip(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { !it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress ?: "?"
    } catch (_: Exception) { "?" }
}
