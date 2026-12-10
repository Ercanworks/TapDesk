plugins {
    id("com.android.application")
}

android {
    namespace = "com.tapdesk"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.tapdesk"
        minSdk = 30
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(files("libs/tsbridge.aar"))
}
