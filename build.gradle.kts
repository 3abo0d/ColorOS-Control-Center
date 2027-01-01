plugins { id("com.android.application") version "8.5.2" }
android {
    signingConfigs { getByName("debug") { storeFile = file("cgx-release.jks"); storePassword = System.getenv("KEY_PASS"); keyAlias = "cgx"; keyPassword = System.getenv("KEY_PASS") } }
    namespace = "cgx.coloros"
    compileSdk = 34
    defaultConfig { applicationId = "cgx.coloros.cc"; minSdk = 29; targetSdk = 34; versionCode = 75; versionName = "4.28.1" }
    sourceSets { getByName("main") { manifest.srcFile("AndroidManifest.xml"); java.srcDirs("src"); res.srcDirs("res"); assets.srcDirs("meta") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { compileOnly("de.robv.android.xposed:api:82") }
