import java.util.Properties

// The Wear OS app: shows what the phone's scan finds and vibrates on its alerts, over Bluetooth. No library, no Google service.
plugins { id("com.android.application") }

// One version for both apps, kept in app/build.gradle.kts.
val appScript = providers.fileContents(rootProject.layout.projectDirectory.file("app/build.gradle.kts")).asText.get()
val appVersionName = Regex("appVersionName = \"([^\"]+)\"").find(appScript)!!.groupValues[1]
val appVersionCode = Regex("appVersionCode = (\\d+)").find(appScript)!!.groupValues[1].toInt()

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

base.archivesName.set("RFSentinel-v$appVersionName-wear")

android {
    namespace = "com.rfsentinel.app.wear"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rfsentinel.app.wear"
        minSdk = 30
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
    }
    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            vcsInfo { include = false }
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517") // Android's own is a stub in unit tests
}
