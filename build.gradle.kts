plugins { id("com.android.application") version "8.5.2" }
android {
    namespace = "cgx.coloros"
    compileSdk = 34
    defaultConfig { applicationId = "cgx.coloros.cc"; minSdk = 29; targetSdk = 34; versionCode = 2; versionName = "0.1.1-probe" }
    sourceSets { getByName("main") { manifest.srcFile("AndroidManifest.xml"); java.srcDirs("src"); assets.srcDirs("meta") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { compileOnly("de.robv.android.xposed:api:82") }
