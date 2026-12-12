package github.idrisokys.myl.common

import github.idrisokys.myl.L

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Resmi Google Lens'e TARAYICININ kendisi yükler: 127.0.0.1'de küçük bir sayfa sunulur, sayfa resmi
 * forma koyup Google'a POST eder (çerez/oturum tarayıcıda kalır). Galerim görüntüleyicisi ve
 * Paylaş menüsündeki "Myl Lens" aynı kodu kullanır.
 */
object LensSearch {
    private val ui = Handler(Looper.getMainLooper())

    /** Hazır bir bitmap'i (ör. ekran görüntüsü) gönderir; JPEG'e çevirme arka planda yapılır. */
    fun startBitmap(ctx: Context, bmp: android.graphics.Bitmap) = start(ctx) {
        val bo = java.io.ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, bo)
        ByteArrayInputStream(bo.toByteArray())
    }

    /** [open] resmin akışını verir (dosya ya da content://). Arka planda çalışır; hata olursa kısa bildirim gösterir. */
    fun start(ctx: Context, open: () -> InputStream?) {
        val app = ctx.applicationContext
        Thread {
            var server: java.net.ServerSocket? = null
            try {
                val raw = (open() ?: throw Exception("open")).use { it.readBytes() }
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
                var ss = 1
                while (maxOf(o.outWidth, o.outHeight) / ss > 1200) ss *= 2
                var b = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = ss }) ?: throw Exception("decode")
                val deg = try {
                    when (android.media.ExifInterface(ByteArrayInputStream(raw)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                        6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f
                    }
                } catch (e: Exception) { 0f }
                if (deg != 0f) b = android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(deg) }, true)
                val bos = java.io.ByteArrayOutputStream()
                b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bos)
                val b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
                val action = "https://www.google.com/searchbyimage/upload"
                val html = "<!doctype html><html><head><meta charset=utf-8><meta name=referrer content=no-referrer><meta name=viewport content='width=device-width,initial-scale=1'></head>" +
                    "<body style='font-family:sans-serif;text-align:center;padding-top:30vh;color:#555'>${L("Google Lens açılıyor…", "Opening Google Lens…")}" +
                    "<form id=f method=post enctype='multipart/form-data' action='$action'><input type=file name=encoded_image id=i><input type=hidden name=image_content value=''></form>" +
                    "<script>var b=atob('$b64');var a=new Uint8Array(b.length);for(var k=0;k<b.length;k++)a[k]=b.charCodeAt(k);" +
                    "var dt=new DataTransfer();dt.items.add(new File([a],'image.jpg',{type:'image/jpeg'}));" +
                    "document.getElementById('i').files=dt.files;document.getElementById('f').submit();</script></body></html>"
                val body = html.toByteArray(Charsets.UTF_8)
                val srv = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")); server = srv
                srv.soTimeout = 60000
                val port = srv.localPort
                // Rastgele yol belirteci: aynı cihazdaki başka bir uygulama portu tarayıp "/" isteğiyle resmi alamasın
                val token = java.security.SecureRandom().let { rnd -> ByteArray(16).also { rnd.nextBytes(it) } }
                    .joinToString("") { "%02x".format(it) }
                ui.post {
                    try {
                        app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:$port/$token"))
                            .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) { Notice.show(app, L("Tarayıcı açılamadı", "Could not open browser"), false) }
                }
                var served = false
                while (!served) {
                    val c = srv.accept()
                    try {
                        c.soTimeout = 5000
                        val rd = java.io.BufferedReader(java.io.InputStreamReader(c.getInputStream()))
                        val line = rd.readLine() ?: ""
                        while (true) { val h = rd.readLine() ?: break; if (h.isEmpty()) break }
                        val os = c.getOutputStream()
                        if (line.startsWith("GET /$token ")) {
                            os.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            os.write(body); served = true
                        } else os.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        os.flush()
                    } catch (e: Exception) {} finally { try { c.close() } catch (e: Exception) {} }
                }
            } catch (e: Exception) {
                ui.post { Notice.show(app, L("Lens açılamadı", "Could not open Lens"), false) }
            } finally { try { server?.close() } catch (e: Exception) {} }
        }.start()
    }
}
