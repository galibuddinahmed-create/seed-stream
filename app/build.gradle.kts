plugins {
    id("com.android.application")
}

// GitHub Actions supplies the run number (so every build can update the previous one)
// and the signing key. Local builds without these produce an unsigned APK.
val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
val signingStoreFile: String? = System.getenv("SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.gahmed.seedstream"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.gahmed.seedstream"
        minSdk = 26
        targetSdk = 37
        versionCode = ciRunNumber
        versionName = "1.0.$ciRunNumber"
        buildConfigField("String", "TEST_SERVER", "\"\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            if (signingStoreFile != null) {
                storeFile = file(signingStoreFile)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                storeType = "pkcs12"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            // For the emulator test only: x86_64 libraries, and a stand-in for TorBox and TVmaze.
            ndk {
                abiFilters.addAll(listOf("arm64-v8a", "x86_64"))
            }
            val testServer = providers.gradleProperty("testServer").getOrElse("")
            buildConfigField("String", "TEST_SERVER", "\"$testServer\"")
        }
        getByName("release") {
            // Xiaomi / Redmi / POCO phones are all 64-bit ARM. Shipping only that keeps the APK small.
            ndk {
                abiFilters.add("arm64-v8a")
            }
            // The torrent engine and the video player are native libraries reached through JNI;
            // shrinking would strip the Java classes they call back into.
            isMinifyEnabled = false
            signingConfig = if (signingStoreFile != null) signingConfigs.getByName("release") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // Compress the native libraries inside the APK: a much smaller download.
            useLegacyPackaging = true
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // libtorrent (the engine inside qBittorrent and Deluge), via libtorrent4j
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-39")
    debugImplementation("org.libtorrent4j:libtorrent4j-android-x86_64:2.1.0-39")
    // VLC's player: plays MKV/MP4/AVI, HEVC, AC3/DTS and built-in subtitles
    implementation("org.videolan.android:libvlc-all:3.7.7")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests (Android's copy only works on a phone)
    testImplementation("org.json:json:20260814")
}
