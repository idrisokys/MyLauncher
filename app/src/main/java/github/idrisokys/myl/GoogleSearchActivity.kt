package github.idrisokys.myl

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import github.idrisokys.myl.common.Notice
import java.net.URLEncoder

/**
 * Kopyalama balonundaki "Cihaza gönder" (REMOTE_COPY) listesinde "Google ile ara":
 * kopyalanan metin ClipData ile gelir, Google'da aranır (arayüzsüz, hemen kapanır).
 */
class GoogleSearchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = extractText().trim()
        if (text.isEmpty()) {
            Notice.showThenFinish(this, L("Aranacak bir şey bulunamadı", "Nothing to search"), false)
            return
        }
        try {
            val q = URLEncoder.encode(text.take(2000), "UTF-8")
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$q"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        } catch (e: Exception) {
            Notice.showThenFinish(this, L("Arama açılamadı", "Could not open search"), false)
        }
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
        return parts.joinToString(" ")
    }
}
