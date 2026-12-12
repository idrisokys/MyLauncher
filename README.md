# MyLauncher (MyL)

[English](README.en.md) · **Türkçe** · [Ana ekranın kullanımı](docs/HOME_SCREEN.tr.md) · [Ekosistem](docs/ECOSYSTEM.tr.md)

MyLauncher, Android telefonlar için bir başlatıcı uygulamadır. Uygulamanın şu işlevleri vardır:

- Notlarım: not ve link klasörü
- Galerim
- Dosyalarım
- Hızlı Paylaş
- Dosya sunucusu

Hızlı Paylaş, Plan (macOS) ve ATV Basic (Android TV) uygulamalarıyla aynı yerel ağ protokolünü kullanır.

![Ekosistem](docs/architecture-tr.png)

## Gereksinimler

- Android 10 (API 29) veya daha yeni bir sürüm
- arm64-v8a işlemcili bir cihaz

## Dil

Uygulama, cihazın dilini kullanır. Türkçe cihazda uygulama Türkçe olur. Diğer tüm cihazlarda uygulama İngilizce olur. Uygulamada yalnızca `tr` ve `en` dilleri vardır (`localeFilters`).

Geliştiriciler için bilgi:

- Kodda `L("türkçe", "english")` kullan (`app/.../myl/Strings.kt`).
- Manifest etiketleri ve kısayollar için `res/values` (İngilizce) ve `res/values-tr` (Türkçe) kullan.

## Kullanım

Tam anlatım için [Ana ekranın kullanımı](docs/HOME_SCREEN.tr.md) belgesini oku.

Üst çubukta beş öğe vardır. Ana işlevi başlatmak için öğeye dokun. İkinci işlevi başlatmak için öğeyi basılı tut.

| Öğe | Dokun | Basılı tut |
|---|---|---|
| Kamera | Galerim açılır | Varsayılan kamera açılır |
| Gün sayısı | Hızlı Paylaş açılır veya kapanır | Açık cihazlar gösterilir |
| Arama kutusu | Aramak için metin yaz | Yok |
| Klasör | Dosyalarım açılır | Menü açılır |
| Kalem | Notlarım açılır | Dosya sunucusu başlar veya durur |

## Hızlı Paylaş

Hızlı Paylaş, aynı yerel ağdaki cihazlar arasında dosya gönderir. Bulut ve hesap gerekmez.

Bir cihaza dosya göndermek için:

1. Cihazları aynı Wi-Fi ağına bağla.
2. Gün sayısına dokun. Sayı yeşil olur.
3. Gün sayısını basılı tut.
4. Cihazın adına dokun.
5. Dosyaları seç.

Dosyalar o cihazın Download klasörüne gider. Uygulama, aynı adlı bir dosyanın üzerine yazmaz. Uygulama yeni dosyanın adına `_1` ekler (`ad_1.uzantı`).

Uygulamanın dosya izni yoksa izin ekranı açılır. İzni ver.

### Otomatik eşitleme

Hızlı Paylaş açıkken `NoteSync.autoScan` cihaz arar. Tarama şu durumlarda başlar:

- Servis başlar.
- Ağ gelir.
- Ağ değişir.

Uygulama, bulduğu her açık cihazla Link klasörünü eşitler. Fark yoksa uygulama bir şey yapmaz. Uygulama, 20 saniye içindeki tetiklemeleri birleştirir. Logcat etiketi `QS` olur.

## Dosya sunucusu

UYARI: DOSYA SUNUCUSU ŞİFRESİZ HTTP KULLANIR. YALNIZCA GÜVENDİĞİN AĞDA KULLAN. İŞİN BİTİNCE DURDUR.

Dosya sunucusu salt okunurdur. Yalnızca `GET`, `HEAD`, `PROPFIND` ve `OPTIONS` yöntemlerini kabul eder. Sunucu 8080 portunu kullanır. Kök klasör `<ana depolama>/server` klasörüdür.

Dosya sunucusunu başlatmak veya durdurmak için kalem simgesini basılı tut. Sunucu açıkken kalem simgesi mavidir. Bildirim, sunucunun adresini gösterir (`http://<ip>:8080`).

## İzin komutu

Uygulamaya `PROJECT_MEDIA` uygulama işlemini vermek için bu komutu cihazda çalıştır (örneğin `adb shell` ile):

```
appops set github.idrisokys.myl PROJECT_MEDIA allow
```

## Derleme

### Rust yerel kütüphanesi

`native/` içindeki Rust crate'i ağır işleri yapar. Bu işler dosya tarama, arama, ZIP, metin özeti ve küçük resimdir.

Uygulamayı bilgisayarında derlemek için:

1. Rust hedefini kur:
   ```
   rustup target add aarch64-linux-android
   ```
2. `cargo-ndk` kur:
   ```
   cargo install cargo-ndk --locked
   ```
3. `ANDROID_NDK_HOME` değişkenini ayarla.
4. Release APK'yı derle:
   ```
   gradle assembleRelease
   ```

`buildRust` görevi `.so` dosyasını otomatik olarak üretir.

`cargo-ndk` kurulu değilse uygulama yine derlenir. Uygulama bu durumda Rust kodu yerine Kotlin kodunu kullanır. `.so` dosyası yoksa veya bir Rust çağrısı başarısız olursa uygulama yine Kotlin kodunu kullanır.

### İmzalama

1. `keystore.properties.example` dosyasını `keystore.properties` olarak kopyala.
2. Yeni dosyaya kendi keystore bilgilerini yaz.

`keystore.properties` dosyası yoksa Gradle, release APK'yı debug anahtarıyla imzalar.

`keystore.properties` dosyasını Git'e ekleme.

### Otomatik derleme (CI)

`build.yml` iş akışı APK'yı derler. İş akışı, `main` veya `master` dalına push yaptığında başlar. Actions sekmesinden elle de başlatabilirsin.

İş akışı şu adımları yapar:

1. `qshare_core/` ve `native/` testlerini çalıştırır.
2. Release APK'yı derler.
3. `Myl.apk` dosyasını release olarak yayınlar. Release başlığı, son commit'in konusudur.

### Testler

```
cd qshare_core && cargo test --release
cd native && cargo test --release
```

`qshare_core` testleri tam bir protokol ve eşitleme testi yapar.

## Ortak çekirdek (`qshare_core`)

`qshare_core/` crate'inde alma sunucusu, dosya gönderme işlevi ile Link ve Download eşitlemesi vardır. Bu crate, Plan uygulamasındakiyle aynıdır. Yalnızca `std` kullanır ve bağımlılığı yoktur.

`native/src/share_jni.rs` JNI köprüsüdür. Kotlin, `Native.serverStart`, `Native.serverPoll`, `Native.send` ve `Native.sync` işlevlerini kullanır. Tel protokolü Kotlin sürümüyle aynıdır.

Android'e özgü davranışı `qshare_core` yapılandırmasıyla seçersin:

- Download kapsamı (`X-Root: dl`)
- Silinen öğeler `.onemsiz` klasörüne taşınır.
- `ad_1.uzantı` adlandırması
- Link'te gizli klasörlerin eşitlenmesi
- Bağlantının başlaması ve bitmesi için olaylar (Wi-Fi ve CPU kilidi)
- Dosya tanıtıcısından gönderme (`content://`)

Her repoda `qshare_core/` kendi kopyasıyla aynı dizinde durur. Tek kaynak kullanmak için Git submodule kullan:

1. `git submodule add <qshare_core-repo-adresi> qshare_core` komutunu çalıştır.
2. CI iş akışında `actions/checkout` adımına `submodules: true` ekle.

## Hız iyileştirmeleri

- `qshare_core/mdns.rs` ve `Native.mdnsBrowse`: Rust, cihazları `NsdManager` ile paralel bulur. `NsdManager` yedek olarak kalır.
- `qshare_core/share/server.rs`: alma sunucusu bloklayan `accept` kullanır. 40 ms yoklama kaldırıldı.
- `native/src/tree.rs` ve `Native.walkForSearch`: `Store.search` için klasör yürüyüşünü Rust yapar. Kotlin yürüyüşü yedektir.
- `native/src/thumbcache.rs` ve `Native.thumbGet`, `Native.thumbPut`, `Native.thumbTrim`: uygulama galeri küçük resimlerini ve video karelerini `cacheDir/thumbs` içinde JPEG olarak saklar. Sınır 96 MB'tır. Uygulama saydam görüntüleri önbelleğe yazmaz.
- `GalleryActivity`: sıralama, her dosya için tek bir `lastModified()` çağrısı kullanır.
- `CropWallpaperActivity.render()`: arka plan iş parçacığında çalışır.

Not: Bu değişiklikler Rust derleyicisi ve Android SDK olmayan bir ortamda yazıldı. İlk CI çalıştırması derleme hataları gösterebilir.

## Lisans

[LICENSE](LICENSE) dosyasına bak. Figtree yazı tipi lisansı `FONT-LICENSE-Figtree-OFL.txt` dosyasındadır.
