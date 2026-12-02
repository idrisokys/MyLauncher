package github.idrisokys.myl

import android.app.Application

/** Her süreçte (arayüz, servisler, alıcılar) Link klasörü konumunun bilinmesi için Store'u başlatır. */
class MylApp : Application() {
    override fun onCreate() { super.onCreate(); Store.init(this) }
}
