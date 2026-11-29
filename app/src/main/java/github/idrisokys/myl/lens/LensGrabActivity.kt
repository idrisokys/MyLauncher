package github.idrisokys.myl.lens

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import github.idrisokys.myl.L
import github.idrisokys.myl.common.FirstSetup
import github.idrisokys.myl.common.Notice

/**
 * Ana ekrandaki "Myl Lens" simgesi ve Hızlı Ayarlar kutucuğu bunu açar. Şeffaf kalır, kısa süre bekler (panel/animasyon
 * kapansın), sonra MyL asistan olarak seçiliyse sistemden ekran görüntüsünü ister; değilse asistan ayarını açar.
 * MediaProjection ve erişilebilirlik izni GEREKMEZ.
 */
class LensGrabActivity : Activity() {
    private val setup by lazy { FirstSetup(this) { finish() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // MyL simgesinden ilk giriş: bir kereliğine varsayılan başlatıcı + asistan sorulur (onResume'da; bitince kapanır)
        if (FirstSetup.pending(this)) return
        if (b != null) { finish(); return }
        if (LensVoiceService.inst == null) {
            // Henüz varsayılan asistan değil: tek seferlik ayar
            try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (e2: Exception) { Notice.show(this, L("Varsayılan asistan ayarı açılamadı", "Could not open assistant settings"), false) }
            }
            finish(); return
        }
        Handler(Looper.getMainLooper()).postDelayed({
            LensVoiceService.trigger()
            finish()
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }, 450)
    }

    override fun onResume() {
        super.onResume()
        if (FirstSetup.pending(this)) setup.resume()
    }
}
