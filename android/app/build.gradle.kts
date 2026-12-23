import org.gradle.internal.os.OperatingSystem

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val rustDir = rootProject.projectDir.resolve("../rust")
val jniOut = layout.buildDirectory.dir("rustJniLibs")
val bindingsOut = layout.buildDirectory.dir("generated/uniffi")
val emulatorAbi = providers.gradleProperty("emulatorAbi").orNull
val releaseAbis = listOf("arm64-v8a", "armeabi-v7a")
val buildAbis = if (emulatorAbi == "x86") listOf("x86") else releaseAbis

android {
    namespace = "de.iptvplayer.app"
    compileSdk = 36

    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "de.iptvplayer.app"

        minSdk = 25
        targetSdk = 36
        versionCode = 77
        versionName = "0.20.2"

        ndk { abiFilters += buildAbis }
    }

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

            signingConfig = signingConfigs.getByName(if (ciKeystore != null) "ci" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }

    androidResources { localeFilters += listOf("en", "de", "tr", "es", "ru", "sq") }

    packaging { jniLibs { useLegacyPackaging = true } }

    sourceSets["main"].jniLibs.srcDir(jniOut)
    sourceSets["main"].java.srcDir(bindingsOut)
}

val cargoNdkBuild by tasks.registering(Exec::class) {
    description = "Baut iptv-core für alle Android-ABIs"
    workingDir = rustDir
    commandLine(
        "cargo", "ndk",
        *buildAbis.flatMap { listOf("-t", it) }.toTypedArray(),
        "--platform", "25",
        "-o", jniOut.get().asFile.absolutePath,
        "build", "--release", "-p", "iptv-core",
    )
    inputs.dir(rustDir.resolve("iptv-core/src"))
    inputs.file(rustDir.resolve("iptv-core/Cargo.toml"))
    inputs.files(rustDir.resolve("Cargo.toml"), rustDir.resolve("Cargo.lock"), rustDir.resolve(".cargo/config.toml"))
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
    testImplementation("junit:junit:4.13.2")
    val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")

    implementation("net.java.dev.jna:jna:5.17.0@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
