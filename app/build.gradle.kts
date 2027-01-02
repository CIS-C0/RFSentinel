import java.util.Properties
import java.time.Duration

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("com.google.protobuf")
}

// Bump both for every release. versionName ends up in the APK file name.
val appVersionCode = 106
val appVersionName = "2.67.0"

// Release signing credentials live in keystore.properties (git-ignored).
// Without that file, release builds are produced unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Mapbox public token (Settings > Map > Map provider) from local.properties (git-ignored), never the repo.
// Without it the Mapbox choice is unavailable and the map stays on OpenFreeMap.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val mapboxToken: String = localProps.getProperty("MAPBOX_ACCESS_TOKEN", "").trim()
// RadioReference developer key for the app, same handling: users then only type their own login. Full build only.
val radioReferenceKey: String = localProps.getProperty("RADIOREFERENCE_APP_KEY", "").trim()

// True for a FOSS-only build (see settings.gradle.kts): no full flavor, no Mapbox SDK, no Mapbox server.
val fossOnly = (gradle as ExtensionAware).extra["fossOnly"] as Boolean

// APKs come out as RFSentinel-v<versionName>-<buildType>.apk
base.archivesName.set("RFSentinel-v$appVersionName")

android {
    namespace = "com.rfsentinel.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rfsentinel.app"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    // full: everything, with the optional Mapbox map. foss: only free software (no Mapbox SDK), for F-Droid and
    // anyone who wants it; the map is OpenFreeMap. Same app ID, so either one replaces the other.
    flavorDimensions += "maps"
    productFlavors {
        if (!fossOnly) create("full") {
            dimension = "maps"
            buildConfigField("String", "MAPBOX_TOKEN", "\"$mapboxToken\"")
            buildConfigField("String", "RR_APP_KEY", "\"$radioReferenceKey\"")
            // Whisper call transcripts (src/full/cpp): ARM phones, and the x86_64 emulator for debug builds.
            externalNativeBuild { cmake {
                // 16 KB-page alignment (Android 15+ devices with 16 KB pages; NDK r27 still links for 4 KB by default).
                arguments += listOf("-DRFS_WHISPER=ON", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            } }
        }
        // No token in the FOSS build: it has no Mapbox map, and F-Droid's build of it must match ours byte for byte.
        create("foss") {
            dimension = "maps"
            buildConfigField("String", "MAPBOX_TOKEN", "\"\"")
            buildConfigField("String", "RR_APP_KEY", "\"\"")
        }
    }

    buildTypes {
        debug {
            // Installs next to the release app (demo data, screenshots) without touching it.
            applicationIdSuffix = ".debug"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            // No git commit stamped in the APK: an APK built before its release commit then still matches F-Droid's build.
            vcsInfo { include = false }
            // The map engines' native libraries are ~15 MB per CPU type: ARM phones only, 64-bit and 32-bit
            // (older or low-end phones), not the x86 emulator builds, which debug builds keep.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            // R8 shrinks the libraries' unused code; the app's own classes are kept whole (proguard-rules.pro).
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // Whisper for the full flavor only; the FOSS flavor configures it with Whisper off (nothing built), and a FOSS-only
    // build (F-Droid's) has no native build at all, so it needs no NDK.
    if (!fossOnly) {
        ndkVersion = "27.3.13750724"
        externalNativeBuild { cmake { path = file("src/full/cpp/CMakeLists.txt"); version = "3.22.1" } }
        // WhisperDeviceTest's speech sample, from whisper.cpp itself.
        sourceSets.getByName("androidTestFull").assets.srcDir("src/full/cpp/whisper.cpp/samples")
    }

    // Native libraries stored compressed: a much smaller APK to download (unpacked once at install).
    packaging { jniLibs { useLegacyPackaging = true } }

    // No Google-encrypted dependency list in the APK or bundle (F-Droid's scanner flags it; only Play reads it).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "1g"
            it.timeout.set(Duration.ofMinutes(40)) // a stuck test fails the build instead of holding it for ever
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

// Generates WazeProto (the Waze direct backend's wire format) from src/main/proto/waze.proto.
protobuf {
    // -Prfs.protoc=/path/to/protoc uses a local protoc (e.g. a distribution's) instead of the one from Maven Central.
    protoc {
        val local = providers.gradleProperty("rfs.protoc").orNull
        if (local != null) path = local else artifact = "com.google.protobuf:protoc:4.35.0"
    }
    generateProtoTasks {
        all().forEach { task -> task.builtins { maybeCreate("java").option("lite") } }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Pull the list down to check Waze now.
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation("androidx.lifecycle:lifecycle-service:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.activity:activity-ktx:1.13.0")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("com.google.code.gson:gson:2.14.0")
    // ExCam camera databases are XZ-packed (public domain, pure Java).
    implementation("org.tukaani:xz:1.9")
    // QR code for Watchlist › Share by code (encode only, no camera).
    implementation("com.google.zxing:core:3.5.3")
    // Waze direct backend: lite protobuf runtime for the app protocol.
    implementation("com.google.protobuf:protobuf-javalite:4.35.0")

    // OpenStreetMap map view (Apache-2.0, no API key). Tiles are the only network use.
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    // The map engine (3D driving view): vector maps with a real 3D camera. The Vulkan + OpenGL build picks Vulkan only
    // where the phone has it and OpenGL ES everywhere else (the plain build is Vulkan-only and crashes the app on phones
    // without Vulkan, e.g. Android 9 phones with a PowerVR GE8320).
    implementation("org.maplibre.gl:android-sdk-vulkan-opengl:13.8.1")
    // Optional Mapbox map (Settings > Map > Map provider), full build only; needs MAPBOX_ACCESS_TOKEN in local.properties.
    if (!fossOnly) "fullImplementation"("com.mapbox.maps:android-ndk27:11.32.0")
    // Locate's camera view (ARCore: where the phone is, to the centimetre, while it looks around), full build only.
    if (!fossOnly) "fullImplementation"("com.google.ar:core:1.57.0")

    // Android Auto (Car App Library, template-based UI; "projected" = phone-driven Android Auto)
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")
    // Android Auto media-style screen (MediaBrowserServiceCompat).
    implementation("androidx.media:media:1.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.car.app:app-testing:1.7.0")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}
