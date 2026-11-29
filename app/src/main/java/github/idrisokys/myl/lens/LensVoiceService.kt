package github.idrisokys.myl.lens

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession

/**
 * MyL "dijital asistan" olarak seçilince sistem bu servisi çalıştırır. Ekran görüntüsünü MediaProjection ya da
 * erişilebilirlik izni olmadan, Android'in kendi asistan mekanizması (VoiceInteractionSession) verir.
 */
class LensVoiceService : VoiceInteractionService() {
    companion object {
        @Volatile var inst: LensVoiceService? = null

        /** Asistan olarak seçiliyse oturumu ekran görüntüsüyle açar; seçili değilse false döner. */
        fun trigger(): Boolean {
            val s = inst ?: return false
            return try {
                s.showSession(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
                true
            } catch (e: Exception) { false }
        }
    }

    override fun onReady() { super.onReady(); inst = this }
    override fun onShutdown() { if (inst === this) inst = null; super.onShutdown() }
}
