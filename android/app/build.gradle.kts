import org.gradle.internal.os.OperatingSystem

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val rustDir = rootProject.projectDir.resolve("../rust")
val jniOut = layout.buildDirectory.dir("rustJniLibs")
val bindingsOut = layout.buildDirectory.dir("generated/uniffi")

android {
    namespace = "de.iptvplayer.app"
    compileSdk = 36
    // Fest pinnen: ohne passende NDK-Version kann AGP die .so-Dateien nicht strippen.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "de.iptvplayer.app"
        // Fire TV Stick (2. Gen.) läuft mit Fire OS 6 = Android 7.1 (API 25).
        minSdk = 25
        targetSdk = 36
        versionCode = 23
        versionName = "0.9.1"
        // Nur ARM: Handys und alle Fire-TV-Sticks. x86_64 (Emulator) ließ die APK über 30 MB wachsen.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // CI (GitHub Actions): Schlüssel kommt aus GitHub Secrets über Umgebungsvariablen.
    val ciKeystore = System.getenv("SIGNING_KEYSTORE_PATH")
    signingConfigs {
        if (ciKeystore != null) {
            create("ci") {
                storeFile = file(ciKeystore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Gleicher Schlüssel wie die bisherigen APKs: Update ohne Deinstallieren.
            // Lokal: phase2/signing/debug.keystore nach ~/.android/ kopieren. CI: Secrets (siehe README).
            signingConfig = signingConfigs.getByName(if (ciKeystore != null) "ci" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    // Native Bibliotheken komprimiert packen: APK ~10 MB kleiner (Download aufs Handy/Fire TV).
    packaging { jniLibs { useLegacyPackaging = true } }

    sourceSets["main"].jniLibs.srcDir(jniOut)
    sourceSets["main"].java.srcDir(bindingsOut)
}

// --- Rust-Kern bauen (benötigt: rustup-Targets + cargo-ndk, siehe README) ---
val cargoNdkBuild by tasks.registering(Exec::class) {
    description = "Baut iptv-core für alle Android-ABIs"
    workingDir = rustDir
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a", "-t", "armeabi-v7a",
        "--platform", "25",
        "-o", jniOut.get().asFile.absolutePath,
        "build", "--release", "-p", "iptv-core",
    )
    inputs.dir(rustDir.resolve("iptv-core/src"))
    inputs.file(rustDir.resolve("iptv-core/Cargo.toml"))
    outputs.dir(jniOut)
}

val generateUniffiBindings by tasks.registering(Exec::class) {
    description = "Erzeugt die Kotlin-Bindings aus der Host-Bibliothek"
    workingDir = rustDir
    val os = OperatingSystem.current()
    val libName = when {
        os.isWindows -> "iptv_core.dll"
        os.isMacOsX -> "libiptv_core.dylib"
        else -> "libiptv_core.so"
    }
    doFirst {
        project.exec {
            workingDir = rustDir
            commandLine("cargo", "build", "-p", "iptv-core")
        }
    }
    commandLine(
        "cargo", "run", "-p", "uniffi-bindgen", "--",
        "generate", "--config", rustDir.resolve("uniffi-android.toml").absolutePath,
        "--library", rustDir.resolve("target/debug/$libName").absolutePath,
        "--language", "kotlin", "--no-format",
        "--out-dir", bindingsOut.get().asFile.absolutePath,
    )
    inputs.dir(rustDir.resolve("iptv-core/src"))
    inputs.file(rustDir.resolve("uniffi-android.toml"))
    outputs.dir(bindingsOut)
}

tasks.named("preBuild") { dependsOn(cargoNdkBuild, generateUniffiBindings) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Player: ExoPlayer mit HLS (adaptive Bitrate), PlayerView für Bild + Untertitel,
    // OkHttp für Streams (Redirect-Prüfung über den Rust-Kern).
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    // UniFFI-Bindings nutzen JNA
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
