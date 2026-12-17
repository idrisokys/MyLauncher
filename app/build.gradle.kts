import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "github.idrisokys.myl"
    compileSdk = 36

    defaultConfig {
        applicationId = "github.idrisokys.myl"
        minSdk = 29
        targetSdk = 34
        versionCode = 18
        versionName = "1.15"
        // Yalnızca arm64-v8a cihazlar için derle (Android 10+ = minSdk 29)
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    androidResources { localeFilters += listOf("tr", "en") }

    // Tüm uygulamalarda ortak sabit anahtar: her sürüm eskisinin üstüne kurulur
    signingConfigs {
        create("sabit") {
            storeFile = file("sabit.keystore")
            storePassword = "webdav123"
            keyAlias = "webdav"
            keyPassword = "webdav123"
        }
    }

    buildTypes {
        release {
            // R8: kodu küçültür/optimize eder, APK daha küçük ve daha hızlı açılır
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("sabit")
        }
        debug {
            signingConfig = signingConfigs.getByName("sabit")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Notlarım ekranı (eski LinkCepte) Jetpack Compose ile yazılmıştır (Kotlin 2.x: Compose derleyicisi eklenti olarak gelir)
    buildFeatures { compose = true }
    lint { checkReleaseBuilds = false; abortOnError = false }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

// androidphotofilters (editör filtreleri) eski com.android.support:support-compat:25.3.0'ı getiriyor;
// androidx.core ile aynı sınıfları içerdiği için "Duplicate class" hatası verir. Eski paketi çıkarıyoruz.
configurations.all { exclude(group = "com.android.support") }

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// ---- Rust yerel kütüphanesi (native/ → libmylnative.so) ----
// cargo-ndk kuruluysa derleme öncesi .so üretilip src/main/jniLibs altına konur.
// Kurulu değilse görev atlanır; uygulama Kotlin yedek koduyla (Native.ok == false) yine çalışır.
fun hasCargoNdk(): Boolean = try {
    ProcessBuilder("cargo", "ndk", "--version").redirectErrorStream(true).start().waitFor() == 0
} catch (e: Exception) { false }

val buildRust by tasks.registering(Exec::class) {
    group = "build"
    description = "native/ Rust kütüphanesini arm64-v8a için derler"
    workingDir = rootProject.file("native")
    commandLine("cargo", "ndk", "-t", "arm64-v8a", "-o", file("src/main/jniLibs").absolutePath, "build", "--release")
    onlyIf { hasCargoNdk() }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(buildRust) }

dependencies {
    // Galerim'deki sihirli değnek: Fossify temel resim düzenleyicisi (filtre, kırpma, döndürme, çizim)
    implementation(project(":basic-editor"))
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.core:core:1.16.0")
    // Galerim: tam ekran resim/video gezgini (ViewPager)
    implementation("androidx.viewpager:viewpager:1.0.0")
    implementation("androidx.media3:media3-exoplayer:1.7.1")   // Galerim video oynatıcı (yalnızca donanım codec)
    // Notlarım (Compose)
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
}
