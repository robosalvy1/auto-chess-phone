import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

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

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sign release APK with debug keystore if no release keystore is configured,
            // so the produced APK can be installed directly onto any Android phone.
            signingConfig = signingConfigs.getByName("debug")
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
            // Required so libstockfish.so is extracted to nativeLibraryDir with execute permissions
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

val fetchStockfish by tasks.registering {
    val targetFile = file("src/main/jniLibs/arm64-v8a/libstockfish.so")
    val licenseFile = file("src/main/assets/STOCKFISH_LICENSE.txt")
    outputs.file(targetFile)
    onlyIf { !targetFile.exists() }
    doLast {
        val url = "https://github.com/official-stockfish/Stockfish/releases/download/sf_19/stockfish-android-arm64-universal.tar.gz"
        val tmpDir = layout.buildDirectory.dir("tmp/stockfish").get().asFile
        tmpDir.mkdirs()
        val archive = File(tmpDir, "sf19-arm64.tar.gz")
        logger.lifecycle("Downloading Stockfish 19 ARM64 binary from $url ...")
        URI(url).toURL().openStream().use { input ->
            archive.outputStream().use { output -> input.copyTo(output) }
        }
        val proc = ProcessBuilder(
            "tar", "-xzf", archive.absolutePath, "-C", tmpDir.absolutePath,
            "stockfish/stockfish-android-arm64-universal", "stockfish/Copying.txt"
        ).inheritIO().start()
        val exitCode = proc.waitFor()
        if (exitCode != 0) {
            throw GradleException("Failed to extract Stockfish archive (exit code $exitCode)")
        }
        targetFile.parentFile.mkdirs()
        File(tmpDir, "stockfish/stockfish-android-arm64-universal").copyTo(targetFile, overwrite = true)
        licenseFile.parentFile.mkdirs()
        File(tmpDir, "stockfish/Copying.txt").copyTo(licenseFile, overwrite = true)
        logger.lifecycle("Installed Stockfish 19 ARM64 to ${targetFile.path}")
    }
}

tasks.named("preBuild") {
    dependsOn(fetchStockfish)
}
