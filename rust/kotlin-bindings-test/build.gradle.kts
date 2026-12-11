// Prüft die generierten UniFFI-Kotlin-Bindings auf dem Desktop-JVM gegen die
// echte Rust-Bibliothek (ohne Android-SDK). Aufruf: ./gradlew test (siehe README).
plugins { kotlin("jvm") version "2.2.0" }
repositories { mavenCentral() }

val rustDir = projectDir.resolve("..")
val bindings = layout.buildDirectory.dir("generated/uniffi")

val genBindings by tasks.registering(Exec::class) {
    workingDir = rustDir
    commandLine("sh", "-c",
        "cargo build -p iptv-core && cargo run -q -p uniffi-bindgen -- generate " +
        "--library target/debug/libiptv_core.so --language kotlin --no-format --out-dir ${bindings.get().asFile}")
}
sourceSets["test"].kotlin.srcDir(bindings)
tasks.named("compileTestKotlin") { dependsOn(genBindings) }

dependencies {
    testImplementation("net.java.dev.jna:jna:5.17.0")
    testImplementation(kotlin("test"))
}
kotlin { jvmToolchain(21) }
tasks.test {
    useJUnitPlatform()
    systemProperty("jna.library.path", rustDir.resolve("target/debug").absolutePath)
    testLogging { events("passed", "failed"); showStandardStreams = true }
}
