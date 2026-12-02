package github.idrisokys.myl

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import github.idrisokys.myl.common.Notice

/**
 * Kopyalama balonundaki "Cihaza gönder" (REMOTE_COPY) listesinde "WhatsApp ile paylaş":
 * kopyalanan metin WhatsApp'ın kişi seçme ekranına gönderilir (arayüzsüz, hemen kapanır).
 */
class WhatsappShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = extractText().trim()
        if (text.isEmpty()) {
            Notice.showThenFinish(this, L("Paylaşılacak bir şey bulunamadı", "Nothing to share"), false)
            return
        }
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
            try {
                startActivity(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, text).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
                return
            } catch (e: ActivityNotFoundException) { }
            catch (e: Exception) { break }
        }
        Notice.showThenFinish(this, L("WhatsApp bulunamadı", "WhatsApp not found"), false)
    }

    /** EXTRA_TEXT ya da REMOTE_COPY'nin ClipData'sı (metin ya da http/https bağlantısı). */
    private fun extractText(): String {
        intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let { if (it.isNotBlank()) return it }
        val clip = intent.clipData ?: return ""
        val parts = ArrayList<String>()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val t = item.text?.toString()
            if (!t.isNullOrBlank()) { parts.add(t); continue }
            val u = item.uri
            if (u != null && (u.scheme == "http" || u.scheme == "https")) parts.add(u.toString())
        }
        return parts.joinToString("\n")
    }
}
