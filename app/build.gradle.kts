import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Pinned official Stockfish Android ARM64 build with 16 KB ELF page alignment
// (every PT_LOAD segment aligned to 0x4000 for Android 15+ 16 KB page-size devices).
// Corresponding GPLv3 source: https://github.com/official-stockfish/Stockfish/tree/358d1948
val stockfishReleaseTag = "stockfish-dev-20261221-358d1948"
val stockfishArchiveName = "stockfish-android-arm64-universal.tar.gz"
val stockfishArchiveUrl =
    "https://github.com/official-stockfish/Stockfish/releases/download/$stockfishReleaseTag/$stockfishArchiveName"
val stockfishArchiveSha256 = "52e7c12247248d16dabeca42c41a7f91b7d6278d774b45632c8a87bc4aebc8cc"

val generatedStockfishJniDir = layout.buildDirectory.dir("generated/stockfishJniLibs")

android {
    namespace = "com.autochess"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.autochess.player"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Two installable variants:
    // - arm64: bundles 16 KB-aligned native Stockfish ARM64 + Kotlin fallback (for modern Android phones)
    // - universal: pure-Kotlin engine with ZERO native libs (installable on armv7, x86_64, x86, and emulators)
    flavorDimensions += "engine"
    productFlavors {
        create("arm64") {
            dimension = "engine"
        }
        create("universal") {
            dimension = "engine"
            versionNameSuffix = "-universal"
        }
    }

    sourceSets {
        getByName("arm64") {
            jniLibs.srcDir(generatedStockfishJniDir)
        }
    }

    signingConfigs {
        val ksPath = project.findProperty("RELEASE_KEYSTORE_PATH") as String?
        if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = (project.findProperty("RELEASE_KEYSTORE_PASSWORD") as String?) ?: ""
                keyAlias = (project.findProperty("RELEASE_KEY_ALIAS") as String?) ?: ""
                keyPassword = (project.findProperty("RELEASE_KEY_PASSWORD") as String?) ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Uses persistent release keystore if configured via Gradle properties,
            // falling back to debug keystore for local sideload builds.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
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

    buildFeatures {
        viewBinding = true
    }

    packaging {
        jniLibs {
            // Extracts libstockfish.so to nativeLibraryDir with execute permission on Android 10+
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(8192)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val fetchStockfish by tasks.registering {
    val jniOutDir = generatedStockfishJniDir
    val targetFile = jniOutDir.map { it.file("arm64-v8a/libstockfish.so") }
    inputs.property("stockfishReleaseTag", stockfishReleaseTag)
    inputs.property("stockfishArchiveUrl", stockfishArchiveUrl)
    inputs.property("stockfishArchiveSha256", stockfishArchiveSha256)
    outputs.file(targetFile)

    doLast {
        val finalFile = targetFile.get().asFile
        val tmpDir = layout.buildDirectory.dir("tmp/stockfish").get().asFile
        tmpDir.mkdirs()

        val archive = File(tmpDir, stockfishArchiveName)
        if (!archive.exists() || sha256Hex(archive) != stockfishArchiveSha256) {
            val tempDownload = File(tmpDir, "$stockfishArchiveName.part")
            logger.lifecycle("Downloading 16 KB-aligned Stockfish ARM64 ($stockfishReleaseTag)...")
            URI(stockfishArchiveUrl).toURL().openStream().use { input ->
                tempDownload.outputStream().use { output -> input.copyTo(output) }
            }
            val actualHash = sha256Hex(tempDownload)
            if (actualHash != stockfishArchiveSha256) {
                tempDownload.delete()
                throw GradleException(
                    "Stockfish archive SHA-256 mismatch! Expected $stockfishArchiveSha256 but got $actualHash"
                )
            }
            Files.move(tempDownload.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        val extractDir = File(tmpDir, "extracted")
        extractDir.deleteRecursively()
        extractDir.mkdirs()

        val proc = ProcessBuilder(
            "tar", "-xzf", archive.absolutePath, "-C", extractDir.absolutePath,
            "stockfish/stockfish-android-arm64-universal"
        ).inheritIO().start()
        val exitCode = proc.waitFor()
        if (exitCode != 0) {
            throw GradleException("Failed to extract Stockfish archive (exit code $exitCode)")
        }

        val extractedBin = File(extractDir, "stockfish/stockfish-android-arm64-universal")
        if (!extractedBin.exists() || extractedBin.length() < 1_000_000L) {
            throw GradleException("Extracted Stockfish binary missing or truncated: ${extractedBin.path}")
        }

        finalFile.parentFile.mkdirs()
        val stagingFile = File(finalFile.parentFile, "libstockfish.so.tmp")
        extractedBin.copyTo(stagingFile, overwrite = true)
        try {
            Files.move(
                stagingFile.toPath(),
                finalFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                stagingFile.toPath(),
                finalFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
        logger.lifecycle("Prepared 16 KB-aligned Stockfish ARM64 at ${finalFile.path}")
    }
}

tasks.configureEach {
    if (name.startsWith("mergeArm64") && name.endsWith("JniLibFolders")) {
        dependsOn(fetchStockfish)
    }
}
