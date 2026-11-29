package github.idrisokys.myl.lens

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import github.idrisokys.myl.L
import github.idrisokys.myl.common.LensSearch
import github.idrisokys.myl.common.Notice

class LensVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = LensSession(this)
}

/** Arayüzsüz oturum: sistemin verdiği ekran görüntüsünü Google Lens'e gönderir ve kapanır. */
class LensSession(private val ctx: Context) : VoiceInteractionSession(ctx) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        setUiEnabled(false)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (screenshot != null) LensSearch.startBitmap(ctx, screenshot)
        else Notice.show(ctx, L("Ekran alınamadı (asistan ayarında \"Ekran görüntüsünü kullan\" açık olmalı)", "Could not capture the screen"), false)
        finish()
    }
}
