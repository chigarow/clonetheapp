plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "com.clonetheapp"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.clonetheapp"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "1.2"
        testInstrumentationRunner = "com.clonetheapp.CloneInstrumentationRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":core"))
    implementation(libs.coroutines.android)
    implementation(libs.material)
    implementation(libs.appcompat)
    testImplementation(libs.junit)
}
