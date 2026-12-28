import java.io.File
import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing key lives OUTSIDE the repo (repo is public — never commit a
// keystore). Local builds use $DOST_KEYSTORE or
// ~/workspace/dost-signing/dost-debug.keystore when present, so updates
// keep the same signature. Without it (e.g. GitHub Actions), Gradle's
// default debug signing is used.
val dostKeystoreFile: File? = listOfNotNull(
    System.getenv("DOST_KEYSTORE")?.let { File(it) },
    File(System.getProperty("user.home"), "workspace/dost-signing/dost-debug.keystore")
).firstOrNull { it.exists() }

// Download the offline Hindi voice model in CI (44 MB, too big to commit).
// It lands in assets/model-hi and is bundled into the APK.
val voskModelDir = file("src/main/assets/model-hi")
val downloadVoskModel by tasks.registering {
    outputs.dir(voskModelDir)
    doLast {
        if (File(voskModelDir, "am/final.mdl").exists()) return@doLast
        val zipFile = layout.buildDirectory.file("vosk-model-small-hi-0.22.zip").get().asFile
        zipFile.parentFile.mkdirs()
        if (!zipFile.exists() || zipFile.length() < 40_000_000) {
            println("Downloading Vosk Hindi model...")
            URL("https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip")
                .openStream().use { input ->
                    zipFile.outputStream().use { output -> input.copyTo(output) }
                }
        }
        voskModelDir.mkdirs()
        copy {
            from(zipTree(zipFile)) {
                eachFile {
                    // Strip top folder vosk-model-small-hi-0.22/
                    path = path.substringAfter("/", path)
                }
                includeEmptyDirs = false
            }
            into(voskModelDir)
        }
        // Vosk StorageService uses this uuid file to detect model updates.
        File(voskModelDir, "uuid").writeText("vosk-model-small-hi-0.22")
        println("Vosk Hindi model ready: ${voskModelDir.walkTopDown().count { it.isFile }} files")
    }
}
tasks.named("preBuild") { dependsOn(downloadVoskModel) }

// v5.3: English model too — "Hey Jarvis" + English app names are heard
// by a dedicated English recognizer fed from the SAME mic stream.
val voskEnModelDir = file("src/main/assets/model-en")
val downloadVoskEnModel by tasks.registering {
    outputs.dir(voskEnModelDir)
    doLast {
        if (File(voskEnModelDir, "am/final.mdl").exists()) return@doLast
        val zipFile = layout.buildDirectory.file("vosk-model-small-en-us-0.15.zip").get().asFile
        zipFile.parentFile.mkdirs()
        if (!zipFile.exists() || zipFile.length() < 30_000_000) {
            println("Downloading Vosk English model...")
            URL("https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip")
                .openStream().use { input ->
                    zipFile.outputStream().use { output -> input.copyTo(output) }
                }
        }
        voskEnModelDir.mkdirs()
        copy {
            from(zipTree(zipFile)) {
                eachFile { path = path.substringAfter("/", path) }
                includeEmptyDirs = false
            }
            into(voskEnModelDir)
        }
        File(voskEnModelDir, "uuid").writeText("vosk-model-small-en-us-0.15")
        println("Vosk English model ready: ${voskEnModelDir.walkTopDown().count { it.isFile }} files")
    }
}
tasks.named("preBuild") { dependsOn(downloadVoskEnModel) }
// Ensure models exist before assets are merged (CI artifact was missing them).
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(downloadVoskModel, downloadVoskEnModel)
    }
}


android {
    namespace = "com.manish.dost"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.manish.dost"
        minSdk = 26
        targetSdk = 34
        versionCode = 30
        versionName = "6.2"
        // Vosk ships native libs for these ABIs; keep APK lean.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        getByName("debug") {
            if (dostKeystoreFile != null) {
                storeFile = dostKeystoreFile
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                storeType = "PKCS12"
            }
            // else: leave Gradle's default debug signing untouched
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    // Model assets stay compressed in the APK (smaller download);
    // Vosk StorageService unpacks them via AssetManager on first run.
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75")
}
