package github.idrisokys.myl.files

/** Sistem dosya seçicisinde ("Şuradan aç:") "Geçmiş" olarak görünen, seçimi geri döndüren görev: doğrudan Geçmiş ızgarasıyla açılır (mantık FilesActivity'de). */
class HistoryPickActivity : FilesActivity() {
    override val startInHistory: Boolean get() = true
}
