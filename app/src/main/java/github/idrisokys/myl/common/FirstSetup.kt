package github.idrisokys.myl.common

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import github.idrisokys.myl.L
import github.idrisokys.myl.lens.LensVoiceService

/**
 * İlk açılışta BİR KEZ: önce "varsayılan başlatıcı", sonra "varsayılan asistan" ayarını sorar.
 * Her adımın "soruldu" işareti ayrı tutulur; etkinlik onResume'da resume() çağırır. Başlatıcı seçimi sonrası etkinlik
 * yeniden oluşturulsa bile kalan adım (asistan) bir sonraki onResume'da sorulur.
 */
class FirstSetup(private val a: Activity, private val onDone: () -> Unit) {
    companion object {
        const val REQ_HOME = 7301
        private const val K_L = "setup_launcher_asked"
        private const val K_A = "setup_assistant_asked"
        private fun p(c: Context) = c.getSharedPreferences("myl", Context.MODE_PRIVATE)
        fun pending(c: Context) = !p(c).getBoolean(K_L, false) || !p(c).getBoolean(K_A, false)
    }

    private var showing = false

    /** onResume'dan çağrılır: bekleyen adım varsa ve pencere açık değilse sıradaki soruyu gösterir. */
    fun resume() {
        if (showing || a.isFinishing || a.isDestroyed) return
        next()
    }

    private fun mark(k: String) = p(a).edit().putBoolean(k, true).apply()

    private fun next() {
        if (!p(a).getBoolean(K_L, false)) {
            mark(K_L)
            if (isHome()) { next(); return }
            dialog(
                L("Varsayılan başlatıcı", "Default launcher"),
                L("MyL'yi varsayılan başlatıcı (ana ekran) olarak ayarlamak ister misiniz?", "Set MyL as your default launcher (home screen)?"),
                yes = { requestHome() }, no = { next() }
            )
            return
        }
        if (!p(a).getBoolean(K_A, false)) {
            mark(K_A)
            if (isAssistant()) { onDone(); return }
            dialog(
                L("Varsayılan asistan", "Default assistant"),
                L("MyL'yi varsayılan dijital asistan olarak ayarlamak ister misiniz? (Myl Lens ekran görüntüsü için gerekir)", "Set MyL as your default digital assistant? (Needed for Myl Lens screenshots)"),
                yes = {
                    try { a.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
                    catch (e: Exception) { try { a.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } catch (e2: Exception) {} }
                    onDone()
                },
                no = { onDone() }
            )
            return
        }
        onDone()
    }

    private fun isHome(): Boolean {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return a.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == a.packageName
    }

    private fun isAssistant(): Boolean {
        if (LensVoiceService.inst != null) return true
        return try {
            listOf("assistant", "voice_interaction_service").any {
                Settings.Secure.getString(a.contentResolver, it)?.startsWith(a.packageName + "/") == true
            }
        } catch (e: Exception) { false }
    }

    /** Sonuç beklenmez: dönüşte etkinliğin onResume'u resume() ile sıradaki adıma (asistan) geçer. */
    private fun requestHome() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = a.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) {
                    a.startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), REQ_HOME)
                    return
                }
            }
        } catch (e: Exception) {}
        for (act in listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) {
            try { a.startActivity(Intent(act)); return } catch (e: Exception) {}
        }
        next()
    }

    private fun dialog(title: String, msg: String, yes: () -> Unit, no: () -> Unit) {
        if (a.isFinishing || a.isDestroyed) return
        showing = true
        var handled = false
        fun once(f: () -> Unit) { if (!handled) { handled = true; showing = false; f() } }
        AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setMessage(msg)
            .setPositiveButton(L("Ayarla", "Set")) { _, _ -> once(yes) }
            .setNegativeButton(L("Şimdi değil", "Not now")) { _, _ -> once(no) }
            .setOnCancelListener { once(no) }
            .show()
    }
}
