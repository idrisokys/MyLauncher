package github.idrisokys.myl.lens

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import github.idrisokys.myl.L
import github.idrisokys.myl.common.LensSearch
import github.idrisokys.myl.common.Notice

/**
 * Ana ekrandaki "Myl Lens" simgesi: şeffaf açılır, sistemin ekran yakalama onayını ister, ekran görüntüsünü alır
 * ve Google Lens'e gönderir (sonuç tarayıcıda açılır). Erişilebilirlik izni gerekmez.
 */
class LensGrabActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (b != null) { finish(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: "tek uygulama" seçeneğini gizle, yalnızca tüm ekran
        val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else mpm.createScreenCaptureIntent()
        try { startActivityForResult(i, 1) } catch (e: Exception) { finish() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(rc: Int, res: Int, data: Intent?) {
        super.onActivityResult(rc, res, data)
        if (rc != 1 || res != RESULT_OK || data == null) { finish(); return }
        LensCaptureService.onShot = { bmp -> LensCaptureService.onShot = null; if (!isDestroyed) handle(bmp) }
        LensCaptureService.start(this, res, data)
    }

    private fun handle(bmp: Bitmap?) {
        if (bmp == null) { Notice.showThenFinish(this, L("Ekran alınamadı", "Could not capture the screen"), false); return }
        LensSearch.startBitmap(this, bmp)
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    override fun onDestroy() { LensCaptureService.onShot = null; super.onDestroy() }
}
