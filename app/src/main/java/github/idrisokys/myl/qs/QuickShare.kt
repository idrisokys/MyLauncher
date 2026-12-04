package github.idrisokys.myl.qs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import github.idrisokys.myl.L
import github.idrisokys.myl.Native
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/*
 * Hızlı Paylaş (eski QuickShare uygulaması) — MyL'ye gömülü.
 * Arayüzü yoktur: ana ekrandaki Hızlı Paylaş düğmesi (dokun = aç, basılı tut = kapat) ve Paylaş menüsünde "MyL ile paylaş" (MylShareActivity) vardır.
 * Aynı Wi-Fi'deki cihazlar mDNS ile bulunur, dosyalar düz TCP ile gönderilir/alınır.
 */

private const val TYPE = "_qshare._tcp."
private const val BUF = 1 shl 20
/**
 * TCP soket tamponu (SO_RCVBUF/SO_SNDBUF). 5 GHz Wi-Fi (802.11ac/ax) gecikme x bant genişliği çarpımını karşılayacak
 * kadar büyük pencere için 4 MB istenir; sistem kendi üst sınırına kırpar (büyük istek, küçük istekten kötü olamaz).
 */
private const val SOCK_BUF = 4 shl 20
/** Alıcıda ağ okuma ile disk yazmayı ayıran tampon havuzu: en çok SLOTS × CH = 8 MB (gerektikçe ayrılır). */
private const val CH = 512 * 1024
private const val SLOTS = 16
private class Chunk(val b: ByteArray, val n: Int)   // n < 0: bitti işareti

class Peer(val id: String, val name: String, val host: InetAddress, val port: Int, val svc: String = "")

/** Kısa durum mesajlarını (Dosya alındı / Dosya gönderildi / hata) ana ekrana iletir. Bildirim ve ilerleme çubuğu yoktur. */
object Bus {
    fun set(s: String) { ReceiverService.eventListener?.invoke(s) }
}

/** Aktarım sürerken Wi-Fi ve CPU'yu uyanık tutar; aktarım bitince bırakır (boşta pil harcamaz). */
object Hold {
    private var n = 0
    private var wl: WifiManager.WifiLock? = null
    private var wl2: WifiManager.WifiLock? = null
    private var pl: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    @Synchronized fun acquire(c: Context) {
        if (n++ > 0) return
        val app = c.applicationContext
        wl = (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "qs").apply { setReferenceCounted(false); acquire() }
        // Android 14 öncesinde HIGH_PERF de tutulur: düşük gecikme kilidi yalnızca ön plan + ekran açıkken etkindir.
        if (Build.VERSION.SDK_INT in 29..33) {
            wl2 = (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "qs2").apply { setReferenceCounted(false); acquire() }
        }
        pl = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qs:xfer").apply { setReferenceCounted(false); acquire(30 * 60 * 1000L) }
    }

    @Synchronized fun release() {
        if (n == 0 || --n > 0) return
        try { wl?.release() } catch (e: Exception) { }
        try { wl2?.release() } catch (e: Exception) { }
        try { pl?.release() } catch (e: Exception) { }
        wl = null; wl2 = null; pl = null
    }
}

/** Ağda bulunan cihazlar. */
object Peers {
    private val m = LinkedHashMap<String, Peer>()
    @Synchronized fun put(svc: String, p: Peer) { m[svc] = p }
    @Synchronized fun del(svc: String) { m.remove(svc) }
    @Synchronized fun find(svc: String): Peer? = m[svc]
    @Synchronized fun list(): List<Peer> = m.values.distinctBy { it.id }
    @Synchronized fun clear() { m.clear() }
}

/** Cihaz kimliği: ilk kullanımda üretilen rastgele kimlik (şifreleme / sertifika yok). */
object Identity {
    lateinit var id: String
    lateinit var name: String
    private var ok = false

    @Synchronized
    fun init(c: Context) {
        if (ok) return
        val app = c.applicationContext
        name = Settings.Global.getString(c.contentResolver, "device_name") ?: Build.MODEL
        val sp = app.getSharedPreferences("qs_identity", 0)
        id = sp.getString("id", null) ?: UUID.randomUUID().toString().replace("-", "")
            .also { sp.edit().putString("id", it).apply() }
        ok = true
    }
}

/** Alınan (paylaşılan) dosyaların konumu: Download klasörü. Notlarım eşitlemesi ise <ana dizin>/Link içine yazar. */
object SaveDir {
    fun dir(): File = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
    /** Android 11+: "Tüm dosyalara erişim", Android 10: depolama izni verilmişse ana dizine doğrudan yazılabilir. */
    fun direct(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager()
        else c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
}

/** mDNS (NsdManager): kendini duyurur ve çevredeki cihazları bulur. */
class Discovery(c: Context) {
    private val app = c.applicationContext
    private val nsd = c.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var rl: NsdManager.RegistrationListener? = null
    private var dl: NsdManager.DiscoveryListener? = null
    private val q = ArrayDeque<NsdServiceInfo>()
    private var busy = false
    private val tries = HashMap<String, Int>()
    private val myName get() = "QS" + Identity.id.take(10)
    private val token = nextToken.incrementAndGet()
    @Volatile private var stopped = false

    private companion object { val nextToken = java.util.concurrent.atomic.AtomicLong() }

    fun register(port: Int) {
        val i = NsdServiceInfo().apply {
            serviceName = myName
            serviceType = TYPE
            this.port = port
            setAttribute("n", Identity.name)
            setAttribute("i", Identity.id)
        }
        rl = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(s: NsdServiceInfo?, e: Int) {}
            override fun onUnregistrationFailed(s: NsdServiceInfo?, e: Int) {}
            override fun onServiceRegistered(s: NsdServiceInfo?) {}
            override fun onServiceUnregistered(s: NsdServiceInfo?) {}
        }
        nsd.registerService(i, NsdManager.PROTOCOL_DNS_SD, rl)
    }

    fun browse() {
        rustScan()   // NsdManager'a EK: cihazlar Rust'ta paralel çözülür; bulamazsa NsdManager sonuçları geçerli kalır
        dl = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String?, e: Int) {}
            override fun onStopDiscoveryFailed(t: String?, e: Int) {}
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onServiceFound(s: NsdServiceInfo) { if (s.serviceName != myName) enqueue(s) }
            override fun onServiceLost(s: NsdServiceInfo) { Peers.del(s.serviceName) }
        }
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
    }

    fun stop() {
        stopped = true
        Native.mdnsCancel(token)
        try { rl?.let { nsd.unregisterService(it) } } catch (e: Exception) { }
        try { dl?.let { nsd.stopServiceDiscovery(it) } } catch (e: Exception) { }
    }

    /**
     * Rust mDNS taraması (arka plan). Bulunanlar [Peers]'a eklenir; NsdManager aynı cihazı sonra bulursa kayıt aynı
     * anahtarla (örnek adı) güncellenir. MulticastLock tarama boyunca tutulur.
     */
    private fun rustScan() {
        if (!Native.ok) return
        thread(isDaemon = true, name = "qs-mdns") {
            var lock: WifiManager.MulticastLock? = null
            try {
                val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
                lock = wm.createMulticastLock("qs-mdns").apply { setReferenceCounted(false); acquire() }
                if (stopped) return@thread
                val hits = Native.mdnsBrowse(token, localIpv4(), myName, 3500) ?: return@thread
                if (stopped) return@thread
                for (h in hits) {
                    if (h.id.isEmpty() || h.id == Identity.id || h.port <= 0) continue
                    val a = try { InetAddress.getByName(h.ip) } catch (e: Exception) { null } ?: continue
                    Peers.put(h.instance, Peer(h.id, github.idrisokys.myl.common.cleanLabel(h.name), a, h.port, h.instance))
                }
            } catch (t: Throwable) {
            } finally {
                try { lock?.release() } catch (e: Exception) { }
            }
        }
    }

    @Synchronized private fun enqueue(s: NsdServiceInfo) { q.addLast(s); pump() }

    @Synchronized private fun pump() {
        if (busy) return
        val s = q.removeFirstOrNull() ?: return
        busy = true
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo?, e: Int) {
                // NsdManager çözümlemesi sık sık geçici hata verir; cihaz listeden düşmesin diye 2 kez daha dene.
                synchronized(this@Discovery) {
                    val n = tries[s.serviceName] ?: 0
                    if (n < 2) { tries[s.serviceName] = n + 1; q.addLast(s) }
                }
                done()
            }
            override fun onServiceResolved(i: NsdServiceInfo) {
                val f = i.attributes["i"]?.toString(Charsets.UTF_8)
                val n = i.attributes["n"]?.toString(Charsets.UTF_8)
                val addr = pickAddress(i)
                if (f != null && f != Identity.id && addr != null)
                    { Peers.put(i.serviceName, Peer(f, github.idrisokys.myl.common.cleanLabel(n ?: "?"), addr, i.port, i.serviceName)) }
                synchronized(this@Discovery) { tries.remove(s.serviceName) }
                done()
            }
        })
    }

    /**
     * Çözümlenen adresler arasında IPv4'ü tercih eder. NsdManager bazen IPv6 (özellikle kapsamsız fe80:: link-local)
     * döndürür; bu adrese bağlanılamaz ve cihaz listede görünür ama aktarım hiç başlamaz (Sony TV vb.).
     */
    @Suppress("DEPRECATION")
    private fun pickAddress(i: NsdServiceInfo): InetAddress? {
        if (Build.VERSION.SDK_INT >= 34) {
            val all = i.hostAddresses
            return all.firstOrNull { it is Inet4Address } ?: all.firstOrNull { !it.isLinkLocalAddress } ?: all.firstOrNull()
        }
        return i.host
    }

    @Synchronized private fun done() { busy = false; pump() }
}

/** TCP sunucu: ağdaki cihazlardan gelen dosyaları kabul eder. */
class Receiver(private val ctx: Context) {
    private val active = java.util.concurrent.atomic.AtomicInteger(0)
    private val MAX_CONN = 16
    private val destLock = Any()
    private var ss: ServerSocket? = null
    /** Rust sunucusu (libmylnative.so varsa); yoksa [ss] ile Kotlin sunucusu çalışır. */
    private var rs: Native.Server? = null
    val port get() = rs?.port ?: ss!!.localPort

    /**
     * Rust alma sunucusunu başlatır: Download'a alma + Link/Download eşitleme uç noktaları (Kotlin sunucusuyla aynı tel biçimi).
     * Başlatılamazsa false döner ve Kotlin sunucusuna düşülür.
     */
    private fun startRust(): Boolean {
        if (!Native.ok) return false
        Native.setLang()
        val direct = SaveDir.direct(ctx)
        // Eşitleme YALNIZCA Link klasöründe (Download eşitlemesi kaldırıldı): dl_root her zaman null -> X-Root: dl istekleri reddedilir
        val srv = Native.serverStart(SaveDir.dir(), if (direct) github.idrisokys.myl.Store.dataDir() else null, null)
            ?: return false
        rs = srv
        thread(isDaemon = true, name = "qs-events") { pump(srv) }
        return true
    }

    /** Mac'ten (ya da başka cihazdan) gelen metin/bağlantıyı bu cihazın panosuna kopyalar. */
    private fun setClip(text: String) {
        if (text.isBlank()) return
        Handler(Looper.getMainLooper()).post {
            try {
                ctx.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("QS", text))
                Bus.set(L("Kopyalandı", "Copied"))
            } catch (e: Exception) { Bus.set(L("Kopyalanamadı", "Could not copy")) }
        }
    }

    /** Rust sunucusunun olaylarını işler: kilitler (Hold), medya taraması ve durum mesajları. Sunucu kapanınca biter. */
    private fun pump(srv: Native.Server) {
        var held = 0
        try {
            while (true) {
                val ev = Native.serverPoll(srv) ?: break
                if (ev.size < 3) continue
                when (ev[0]) {
                    "5" -> { Hold.acquire(ctx); held++ }
                    "6" -> if (held > 0) { held--; Hold.release() }
                    "2" -> {
                        MediaScannerConnection.scanFile(ctx, arrayOf(File(ev[2], ev[1]).absolutePath), null, null)
                        Bus.set(L("Dosya alındı", "File received"))
                    }
                    "3" -> Bus.set(L("Alma yarım kaldı", "Transfer incomplete"))
                    "7" -> setClip(ev[1])
                }
            }
        } finally {
            // Sunucu kapandıktan sonra biten bağlantıların "bitti" olayı gelmez: tutulan kilitler burada bırakılır.
            while (held > 0) { held--; Hold.release() }
        }
    }

    fun start() {
        if (startRust()) return
        // Tampon, bind'dan ÖNCE ayarlanmalı; yoksa büyük TCP penceresi (hız) devreye girmez.
        val s = ServerSocket().apply {
            reuseAddress = true
            receiveBufferSize = SOCK_BUF
            bind(InetSocketAddress(0))
        }
        ss = s
        thread(isDaemon = true, name = "qs-accept") {
            while (true) {
                val c = try { s.accept() } catch (e: Exception) { break }
                // Bağlantı başına iş parçacığı sınırsız olmasın (yalnızca Rust yüklenemezse çalışan yedek alıcı)
                if (active.incrementAndGet() > MAX_CONN) { active.decrementAndGet(); try { c.close() } catch (e: Exception) { }; continue }
                thread(isDaemon = true, name = "qs-rx") { try { handle(c) } finally { active.decrementAndGet() } }
            }
        }
    }

    fun stop() {
        rs?.let { Native.serverStop(it) }
        rs = null
        try { ss?.close() } catch (e: Exception) { }
    }

    /** Başlık satırı okur (en fazla 8 KB; sonsuz satıra karşı korumalı). */
    private fun line(i: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = i.read()
            if (c < 0 || c == 10) break
            if (c != 13) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun reply(s: Socket, st: String) {
        s.outputStream.write("HTTP/1.1 $st\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        s.outputStream.flush()
    }

    private fun handle(s: Socket) {
        Hold.acquire(ctx)
        val recvError = L("Alma hatası", "Receive error")
        try {
            s.use {
                s.soTimeout = 30000
                s.tcpNoDelay = true
                // Başlıklar bayt bayt okunduğu için tamponlu akış (sistem çağrısı sayısını düşürür)
                val ins = BufferedInputStream(s.inputStream, 64 * 1024)
                val req = line(ins)
                val method = req.substringBefore(' ')
                val target = req.substringAfter(' ').substringBefore(' ')
                var len = -1L
                var name = "file"
                var sync = false          // Notlarım eşitlemesi: X-Name göreli yoldur (alt klasörlü)
                var mtime = -1L
                var isDir = false
                var root = ""             // "dl": eşitleme Link yerine Download klasöründe
                while (true) {
                    val l = line(ins)
                    if (l.isEmpty()) break
                    val k = l.substringBefore(':').lowercase()
                    val v = l.substringAfter(':').trim()
                    if (k == "content-length") len = v.toLongOrNull() ?: -1L
                    else if (k == "x-name") name = URLDecoder.decode(v, "UTF-8")
                    else if (k == "x-sync") sync = v == "1"
                    else if (k == "x-mtime") mtime = v.toLongOrNull() ?: -1L
                    else if (k == "x-dir") isDir = v == "1"
                    else if (k == "x-root") root = v
                }
                // Klasör eşitleme (cihaz-klasörü düzeni, X-Sub) yalnızca Rust sunucusunda var; Kotlin yedek sunucusu desteklemez.
                if (sync || target == "/m" || target == "/f" || target == "/x" || target == "/d") { reply(s, "501 Not Implemented"); return }

                // Pano: gövde UTF-8 metin (en çok 1 MB), alıcı kendi panosuna kopyalar
                if (method == "POST" && target == "/c") {
                    if (len !in 1..(1L shl 20)) { reply(s, "400 Bad Request"); return }
                    val buf = ByteArray(len.toInt())
                    var got = 0
                    while (got < buf.size) { val n = ins.read(buf, got, buf.size - got); if (n < 0) return; got += n }
                    setClip(String(buf, Charsets.UTF_8))
                    reply(s, "200 OK"); return
                }

                // Yedek sunucu yalnızca POST /u (düz dosya alma) bilir; /r, /b, /g vb. dosya gibi yazılmasın
                if (method != "POST" || target != "/u") { reply(s, "501 Not Implemented"); return }
                if (len < 0) { reply(s, "400 Bad Request"); return }
                // Rust'taki clean_name ile aynı: en çok 120 karakter (çift birimli karakter ortadan bölünmez) ve 200 bayt
                val clean = github.idrisokys.myl.common.cleanFileName(name)

                // Paylaşılan dosyalar Download klasörüne, not eşitlemesi <ana dizin>/Link'e yazılır; izin yoksa ya da yazılamazsa alma reddedilir.
                if (!SaveDir.direct(ctx)) { reply(s, "500 Error"); Bus.set(recvError); return }
                val d = SaveDir.dir().also { it.mkdirs() }
                if (!d.isDirectory || d.usableSpace < len) { reply(s, "507 Insufficient Storage"); Bus.set(recvError); return }

                // Önce .part dosyasına yazılır, başarılı olunca asıl ada çevrilir (aynı adlı dosyanın üzerine yazar).
                // Aynı adlı iki aktarım birbirinin yarım dosyasını bozmasın diye .part adı benzersizdir.
                val file = File(d, "$clean.${UUID.randomUUID().toString().take(8)}.part")
                var ok = false
                try {
                    FileOutputStream(file).use { out ->
                        // Okuyucu (bu iş parçacığı) ağdan okur, yazıcı iş parçacığı diske yazar; yavaş depolama
                        // ağı bekletmez. Havuz boşalınca okuyucu doğal olarak yavaşlar (taşma yok).
                        val free = ArrayBlockingQueue<ByteArray>(SLOTS)
                        var made = 0   // tamponlar gerektikçe ayrılır: küçük dosyada 8 MB boşuna ayrılmaz
                        val full = ArrayBlockingQueue<Chunk>(SLOTS + 1)
                        val werr = AtomicBoolean(false)
                        val wr = thread(isDaemon = true, name = "qs-write") {
                            while (true) {
                                val c = try { full.take() } catch (e: InterruptedException) { break }
                                if (c.n < 0) break
                                // Hata olsa da kuyruk boşaltılmaya devam eder; okuyucu asılı kalmaz.
                                if (!werr.get()) try { out.write(c.b, 0, c.n) } catch (e: Exception) { werr.set(true) }
                                free.add(c.b)
                            }
                        }
                        var left = len
                        var last = -1
                        try {
                            while (left > 0 && !werr.get()) {
                                val b = free.poll() ?: if (made < SLOTS) { made++; ByteArray(CH) } else (free.poll(30, TimeUnit.SECONDS) ?: break)
                                val want = minOf(CH.toLong(), left).toInt()
                                var fill = 0
                                while (fill < want) {
                                    val n = ins.read(b, fill, want - fill)
                                    if (n < 0) break
                                    fill += n
                                }
                                if (fill > 0) full.put(Chunk(b, fill)) else free.add(b)
                                left -= fill
                                val p = ((len - left) * 100 / len).toInt()
                                if (p != last) last = p
                                if (fill < want) break
                            }
                        } finally {
                            full.put(Chunk(ByteArray(0), -1))
                            wr.join()   // bütün yazmalar bitmeden dosya kapanmaz / yeniden adlandırılmaz
                        }
                        ok = left == 0L && !werr.get()
                    }
                } finally {
                    if (ok) {
                        // Download'da aynı adlı dosya varsa üzerine yazılmaz: ad_1, ad_2… olarak kaydedilir
                        // Ad seçimi + yeniden adlandırma tek kilit altında: aynı adlı iki dosya aynı anda gelirse
                        // ikisi aynı hedefi hesaplayıp birbirinin üzerine yazmasın
                        var moved: File? = null
                        synchronized(destLock) {
                            val dest = github.idrisokys.myl.common.uniqueFile(d, clean)
                            if (sync && mtime > 0) file.setLastModified(mtime)   // zaman korunur: eşitlemede "yeni olan kazanır" bunu kullanır
                            if (sync) dest.delete()
                            if (file.renameTo(dest)) moved = dest
                        }
                        val dd = moved
                        if (dd != null) { if (!sync) MediaScannerConnection.scanFile(ctx, arrayOf(dd.absolutePath), null, null) }
                        else { file.delete(); ok = false }
                    } else file.delete()
                }
                reply(s, if (ok) "200 OK" else "500 Error")
                if (!ok) Bus.set(L("Alma yarım kaldı", "Transfer incomplete"))
                else if (!sync) Bus.set(L("Dosya alındı", "File received"))
            }
        } catch (e: Exception) {
            Bus.set(recvError)
        } finally {
            Hold.release()
        }
    }
}

/**
 * Wi-Fi / Ethernet arayüzünün özel (site-local) IPv4 adresi. Rust mDNS soketi bu adrese bağlanır; böylece çok noktaya
 * yayın doğru arayüzden çıkar (mobil veri/VPN üzerinden değil). Bulunamazsa null: sistem seçer.
 */
internal fun localIpv4(): String? = try {
    java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback && it.supportsMulticast() }
        .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth") || it.name.startsWith("ap")) 0 else 1 }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
} catch (e: Exception) { null }

/** Rust'a verilen "ip:port" adresi (IPv6 için köşeli parantezli). */
internal fun hostPort(p: Peer): String {
    val h = p.host
    return if (h is java.net.Inet6Address) "[${h.hostAddress}]:${p.port}" else "${h.hostAddress}:${p.port}"
}

/** Kapsam kimlikli (fe80::…%wlan0) IPv6 adresleri Rust'ın adres çözümleyicisinde çalışmaz; bunlar Kotlin yolunda kalır. */
internal fun rustable(p: Peer): Boolean = Native.ok && !(p.host is java.net.Inet6Address && p.host.hostAddress?.contains('%') == true)

/** Bağlantı kurma aşamasında oluşan hata (veri henüz gönderilmedi; yeniden denemek güvenli). */
private class ConnectFail(cause: Exception) : Exception(cause.message, cause)

/** Çözümlenen adresler arasında IPv4'ü tercih eder (Discovery.pickAddress ile aynı mantık). */
@Suppress("DEPRECATION")
private fun pickAddr(i: NsdServiceInfo): InetAddress? {
    if (Build.VERSION.SDK_INT >= 34) {
        val all = i.hostAddresses
        return all.firstOrNull { it is Inet4Address } ?: all.firstOrNull { !it.isLinkLocalAddress } ?: all.firstOrNull()
    }
    return i.host
}

/**
 * Cihazın adresini/portunu mDNS'ten yeniden çözer. Karşı cihaz servisi yeniden başlatınca port değişir;
 * önbellekteki eski port "connection refused" verir. En çok ~5 sn bekler, bulamazsa null döner.
 */
@Suppress("DEPRECATION")
internal fun reresolve(c: Context, old: Peer): Peer? {
    if (old.svc.isEmpty()) return null
    val nsd = c.getSystemService(Context.NSD_SERVICE) as NsdManager
    repeat(3) {
        val latch = java.util.concurrent.CountDownLatch(1)
        var res: Peer? = null
        val info = NsdServiceInfo().apply { serviceName = old.svc; serviceType = TYPE }
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo?, e: Int) { latch.countDown() }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val addr = pickAddr(i)
                    if (addr != null && i.port > 0) res = Peer(old.id, old.name, addr, i.port, old.svc)
                    latch.countDown()
                }
            })
        } catch (e: Exception) { latch.countDown() }
        latch.await(2, TimeUnit.SECONDS)
        res?.let { return it }
        Thread.sleep(300)   // FAILURE_ALREADY_ACTIVE vb. geçici hatalar için kısa bekleme
    }
    return null
}

object Sender {
    /**
     * Gönderimi arka plan servisine devreder; böylece paylaş ekranı hemen kapanır, aktarım
     * bildirimde ilerleme çubuğuyla sürer. Dosya okuma izni servise de verilir (ClipData + grant).
     * only verilirse sadece o cihaza, verilmezse bulunan tüm cihazlara sırayla gönderir.
     */
    fun submit(c: Context, uris: List<Uri>, only: String?, link: Boolean = false) {
        if (uris.isEmpty()) return
        val clip = ClipData.newRawUri(null, uris[0])
        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        // Not: Intent.setClipData() Intent döndürmez (void), bu yüzden zincirlenemez.
        val i = Intent(c, ReceiverService::class.java).apply {
            action = ReceiverService.ACTION_SEND
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra("only", only)
            putExtra("link", link)
        }
        c.startForegroundService(i)
    }

    /** Servisin arka plan iş parçacığında çalışır. */
    fun run(c: Context, only: String?, uris: List<Uri>, link: Boolean = false) {
        val ps = Peers.list().filter { only == null || it.id == only }
        if (ps.isEmpty()) {
            report(2, L("Cihaz bulunamadı", "No device found"))
            return
        }
        Hold.acquire(c)
        try {
            // Çok dosyada her dosya için bağlantı kurma/yanıt bekleme süresi toplamı yavaşlatır: en fazla 3 paralel bağlantı.
            val tasks = ps.flatMap { p -> uris.map { u -> p to u } }
            val errs = ConcurrentLinkedQueue<String>()
            val pool = Executors.newFixedThreadPool(minOf(3, tasks.size))
            val finished = AtomicInteger(0)
            try {
                tasks.map { (p, u) ->
                    pool.submit {
                        try { one(c, p, u, link) }
                        catch (e: Exception) {
                            val why = e.message ?: L("bağlantı hatası", "connection error")
                            errs.add(L("Hata: ${p.name}: $why", "Error: ${p.name}: $why"))
                        } finally {
                            // Çok dosyada paylaşım penceresine "Gönderiliyor… 2/5" gibi ilerleme bildirilir.
                            val k = finished.incrementAndGet()
                            if (tasks.size > 1 && k < tasks.size)
                                ReceiverService.sendListener?.invoke(0, L("Gönderiliyor… $k/${tasks.size}", "Sending… $k/${tasks.size}"))
                        }
                    }
                }.forEach { it.get() }
            } finally { pool.shutdown() }
            val err: String? = errs.peek()
            if (err != null) report(2, err) else report(1, L("Gönderilme tamamlandı", "Transfer complete"))
        } finally { Hold.release() }
    }

    /**
     * Gönderim sonucunu bildirir. Paylaş penceresi açıksa ona (0 = sürüyor, 1 = tamamlandı, 2 = hata),
     * değilse ana ekrandaki kısa mesaj olarak gösterilir.
     */
    private fun report(state: Int, msg: String) {
        val l = ReceiverService.sendListener
        if (l != null) l(state, msg)
        else Bus.set(if (state == 1) L("Dosya gönderildi", "File sent") else msg)
    }

    private fun one(c: Context, p: Peer, u: Uri, link: Boolean) {
        val errOpen = L("Dosya açılamadı", "Could not open file")
        val cr = c.contentResolver
        var name = "file"
        if (u.scheme == "file") u.lastPathSegment?.let { name = it }
        else cr.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) {
                val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) it.getString(i)?.let { n -> name = n }
            }
        }
        // Link klasörü yalnızca .url / .txt tutar (not eşitlemesi kuralı): başka dosyalar oraya gönderilemez
        if (link && !(name.endsWith(".url", true) || name.endsWith(".txt", true)))
            error(L("Link klasörüne yalnızca .url ve .txt gönderilebilir: $name", "Only .url and .txt files can be sent to Link: $name"))
        val mtime = if (u.scheme == "file") (u.path?.let { File(it).lastModified() } ?: -1L) else -1L
        val afd = cr.openAssetFileDescriptor(u, "r") ?: error(errOpen)
        var len = afd.length
        if (len < 0) {
            // Bazı sağlayıcılar uzunluğu AFD'de vermez; SIZE sütununa bak.
            cr.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) len = it.getLong(0)
            }
        }
        var spool: File? = null
        // Rust yolu: boyut biliniyor ve veri dosyanın başında başlıyorsa tanıtıcı doğrudan Rust'a verilir (src = null).
        val viaRust = !link && len >= 0 && afd.startOffset == 0L && Native.ok
        val src: InputStream?
        if (len < 0) {
            // Boyut hiç bilinmiyorsa önce geçici dosyaya al, sonra boyutuyla gönder.
            afd.close()
            val t = File.createTempFile("tx", null, c.cacheDir).also { spool = it }
            try {
                (cr.openInputStream(u) ?: error(errOpen)).use { i -> t.outputStream().use { o -> i.copyTo(o, BUF) } }
            } catch (e: Exception) { t.delete(); throw e }
            len = t.length()
            src = t.inputStream()
        } else src = if (viaRust) null else afd.createInputStream()
        try {
            try {
                xfer(p, name, len, src, afd, errOpen, link, mtime)
            } catch (e: ConnectFail) {
                // Bağlanılamadı: büyük olasılıkla bayat adres/port. Yeniden çözüp bir kez daha dene.
                val np = reresolve(c, p)
                if (np != null && (np.port != p.port || np.host != p.host)) {
                    Peers.put(np.svc, np)
                    try { xfer(np, name, len, src, afd, errOpen, link, mtime) }
                    catch (e2: ConnectFail) {
                        Peers.del(np.svc)
                        throw Exception("${np.host.hostAddress}:${np.port} → ${e2.message}")
                    }
                } else {
                    Peers.del(p.svc)   // gerçekten ulaşılamıyor: listede bayat kayıt kalmasın
                    throw Exception("${p.host.hostAddress}:${p.port} → ${e.message}")
                }
            }
        } finally {
            try { src?.close() } catch (e: Exception) { }
            try { afd.close() } catch (e: Exception) { }
            spool?.delete()
        }
    }

    /** [src] null ise (Rust yolu) veri [afd] tanıtıcısından Rust ile gider; Rust yoksa/başarısızsa Kotlin akışına düşer. */
    private fun xfer(p: Peer, name: String, len: Long, src: InputStream?, afd: AssetFileDescriptor, errOpen: String, link: Boolean = false, mtime: Long = -1L) {
        if (src != null) { transfer(p, name, len, src, errOpen, link, mtime); return }
        val r = if (rustable(p)) Native.send(hostPort(p), name, afd.parcelFileDescriptor.fd, len) else null
        when (r) {
            null -> transfer(p, name, len, afd.createInputStream(), errOpen, link, mtime)
            Native.SEND_OK -> {}
            Native.SEND_CONNECT -> throw ConnectFail(java.io.IOException(L("bağlanılamadı", "could not connect")))
            Native.SEND_SHORT -> throw Exception(errOpen)
            Native.SEND_REFUSED -> throw Exception(L("Karşı cihaz aktarımı kabul etmedi", "The other device refused the transfer"))
            else -> throw Exception(L("bağlantı hatası", "connection error"))
        }
    }

    private fun transfer(p: Peer, name: String, len: Long, ins: InputStream, errOpen: String, link: Boolean = false, mtime: Long = -1L) {
        // Tampon, connect'ten ÖNCE ayarlanmalı (TCP pencere ölçekleme)
        val s = Socket().apply { sendBufferSize = SOCK_BUF; tcpNoDelay = true; soTimeout = 30000 }
        s.use {
            try { s.connect(InetSocketAddress(p.host, p.port), 10000) } catch (e: java.io.IOException) { throw ConnectFail(e) }
            val out = s.outputStream
            out.write(
                ("POST /u HTTP/1.1\r\nX-Name: ${URLEncoder.encode(name, "UTF-8")}\r\n" +
                    // Link hedefi: Notlarım eşitleme biçimi (X-Sync + X-Sub=bu cihazın adı) ile <ana dizin>/Link/<cihaz adı> içine yazılır
                    (if (link) "X-Sync: 1\r\nX-Sub: ${URLEncoder.encode(Identity.name, "UTF-8")}\r\n" + (if (mtime > 0) "X-Mtime: $mtime\r\n" else "") else "") +
                    "Content-Length: $len\r\nConnection: close\r\n\r\n").toByteArray()
            )
            val b = ByteArray(BUF)
            var sent = 0L
            var last = -1
            while (sent < len) {
                // Dosya gönderim sırasında büyürse protokolü bozmamak için bildirilen uzunluğu aşma.
                val n = ins.read(b, 0, minOf(b.size.toLong(), len - sent).toInt())
                if (n < 0) break
                out.write(b, 0, n)
                sent += n
                val pc = if (len > 0) (sent * 100 / len).toInt() else 0
                if (pc != last) last = pc
            }
            // Dosya kısaldıysa alıcıyı 30 sn bekletmek yerine hemen hata ver.
            require(sent == len) { errOpen }
            out.flush()
            val l = BufferedReader(InputStreamReader(s.inputStream)).readLine()
            require(l?.contains(" 200") == true) { L("Karşı cihaz aktarımı kabul etmedi", "The other device refused the transfer") }
        }
    }
}
