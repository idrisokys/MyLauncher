package github.idrisokys.myl

import github.idrisokys.myl.common.LensSearch
import github.idrisokys.myl.common.Notice
import github.idrisokys.myl.common.isAcceptableIncomingUri

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle

/** Arayüzsüz: Paylaş menüsündeki "Myl Lens". Paylaşılan resmi Google Lens'e gönderir (tarayıcıda sonuç açılır). */
class LensShareActivity : Activity() {
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = intent.data ?: if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)
        if (uri == null || !isAcceptableIncomingUri(this, uri)) { Notice.showThenFinish(this, L("Resim bulunamadı", "Image not found"), false); return }
        val cr = contentResolver
        LensSearch.start(this) { cr.openInputStream(uri) }
        finish()
    }
}
