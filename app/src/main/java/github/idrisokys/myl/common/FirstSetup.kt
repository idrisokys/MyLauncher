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
 * İlk giriş noktası hangisiyse (ana ekran ya da MyL simgesi) orada çalışır; işaret hemen konur, bir daha sorulmaz.
 * Başlatıcı rol isteğinin sonucu için çağıran etkinlik onActivityResult'ı buraya iletmelidir.
 */
class FirstSetup(private val a: Activity, private val onDone: () -> Unit) {
    companion object {
        const val REQ_HOME = 7301
        private const val KEY = "setup_done"
        fun pending(c: Context) = !c.getSharedPreferences("myl", Context.MODE_PRIVATE).getBoolean(KEY, false)
    }

    fun start() {
        a.getSharedPreferences("myl", Context.MODE_PRIVATE).edit().putBoolean(KEY, true).apply()   // bir kerelik: hemen işaretle
        askLauncher()
    }

    /** Çağıranın onActivityResult'ından: başlatıcı isteği dönünce sıradaki adıma (asistan) geçer. */
    fun onActivityResult(req: Int): Boolean {
        if (req != REQ_HOME) return false
        askAssistant()
        return true
    }

    private fun isHome(): Boolean {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return a.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == a.packageName
    }

    private fun isAssistant(): Boolean {
        if (LensVoiceService.inst != null) return true
        return try { Settings.Secure.getString(a.contentResolver, "assistant")?.startsWith(a.packageName + "/") == true } catch (e: Exception) { false }
    }

    private fun askLauncher() {
        if (isHome()) { askAssistant(); return }
        dialog(
            L("Varsayılan başlatıcı", "Default launcher"),
            L("MyL'yi varsayılan başlatıcı (ana ekran) olarak ayarlamak ister misiniz?", "Set MyL as your default launcher (home screen)?"),
            yes = { requestHome() }, no = { askAssistant() }
        )
    }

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
        // Yedek: sistemin varsayılan ana ekran ayarı
        for (act in listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) {
            try { a.startActivity(Intent(act)); break } catch (e: Exception) {}
        }
        askAssistant()
    }

    private fun askAssistant() {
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
    }

    private fun dialog(title: String, msg: String, yes: () -> Unit, no: () -> Unit) {
        if (a.isFinishing || a.isDestroyed) return
        var handled = false
        fun once(f: () -> Unit) { if (!handled) { handled = true; f() } }
        AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setMessage(msg)
            .setPositiveButton(L("Ayarla", "Set")) { _, _ -> once(yes) }
            .setNegativeButton(L("Şimdi değil", "Not now")) { _, _ -> once(no) }
            .setOnCancelListener { once(no) }
            .show()
    }
}
