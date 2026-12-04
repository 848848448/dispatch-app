plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.dispatch.app"
    compileSdk = 34
    defaultConfig { applicationId = "com.dispatch.app"; minSdk = 26; targetSdk = 34; versionCode = 5; versionName = "0.3.2" }
    signingConfigs { create("release") { storeFile = file("keystore.p12"); storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""; keyAlias = "dispatch"; keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD") ?: "" } }
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("release") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.20"); implementation("androidx.core:core-ktx:1.13.1"); implementation("com.squareup.okhttp3:okhttp:4.12.0"); implementation("io.getstream:stream-webrtc-android:1.3.10") }
