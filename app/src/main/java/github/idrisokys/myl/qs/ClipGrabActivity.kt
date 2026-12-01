package github.idrisokys.myl.qs

import android.app.Activity

/**
 * Şeffaf, arayüzsüz etkinlik: Android 10+ arka planda pano okumayı engeller; pencere odağı alınca okuma serbesttir.
 * [ClipSync] pano değişince (okuma engelliyse) bunu başlatır; odak gelince panoyu okutur ve hemen kapanır.
 */
class ClipGrabActivity : Activity() {
    private var done = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        ClipSync.pushFromFocused(this)
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
