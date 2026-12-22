plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ksFile = System.getenv("BSM_KEYSTORE")?.let { file(it) }

android {
    namespace = "com.bsm.scanner"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bsm.scanner"
        minSdk = 24
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        versionName = "2.2." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        ndk {
            if (project.hasProperty("emu")) abiFilters += listOf("x86_64")
            else abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // the Word/Excel/PowerPoint editor page, shared with the Windows program: assets/office
    sourceSets["main"].assets.srcDir("../../shared")

    // One APK for all phones (64-bit and older 32-bit ARM). The emulator test build (-Pemu) is x86_64 only.
    signingConfigs {
        if (ksFile != null && ksFile.exists()) {
            create("release") {
                storeFile = ksFile
                storePassword = System.getenv("BSM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("BSM_KEY_ALIAS") ?: "bsm"
                keyPassword = System.getenv("BSM_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (ksFile != null && ksFile.exists()) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Java 8+ library calls (Map.getOrDefault, streams, java.time) on Android 5-7
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = false; buildConfig = true }
    packaging {
        // post-quantum key files of BouncyCastle (pulled in by PDFBox) are never used: -4 MB
        resources { excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "org/bouncycastle/pqc/**") }
        // store native libraries compressed: a much smaller download (they are unpacked once on install)
        jniLibs {
            useLegacyPackaging = true
            // old 32-bit phones translate with the Google Translate app instead: -6 MB
            excludes += "lib/armeabi-v7a/libtranslate_jni.so"
        }
    }
    lint {
        abortOnError = false; checkReleaseBuilds = false
        // run in CI: APIs newer than minSdk used without a version check
        checkOnly += setOf("NewApi", "InlinedApi")
        textReport = true; textOutput = File("stdout")
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.print:print:1.0.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    // v2: own camera with modes, QR codes, offline OCR (Arabic + English)
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("com.google.zxing:core:3.5.3")
    implementation("cz.adaptech.tesseract4android:tesseract4android-openmp:4.9.0")
}
