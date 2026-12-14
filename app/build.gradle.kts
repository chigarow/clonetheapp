plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Gated tear model tests (Task 9): srcDir + dependency + host task exist ONLY with
// -PtearModel=true AND the .tear/marker file. Checkouts without .tear build clean.
val tearEnabled = providers.gradleProperty("tearModel").orNull?.toBoolean() == true &&
    rootProject.file(".tear/marker").isFile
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
android {
    sourceSets {
        if (tearEnabled) {
            getByName("test") { java.srcDir("src/tearTest/kotlin") }
        }
    }
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":core"))
    implementation(libs.coroutines.android)
    implementation(libs.material)
    implementation(libs.appcompat)
    testImplementation(libs.junit)
    if (tearEnabled) {
        // Composite-substituted from .tear/tear/hosts/kotlin (see settings.gradle.kts).
        testImplementation("dev.tear:tear-host:0.1.0")
    }
}
if (tearEnabled) {
    // Dial-in host process for `tear test --listen <addr>`: tear owns the run and
    // shrinking; this JVM only serves the model. Usage:
    //   tear test --listen 127.0.0.1:19341 --runs 20   (background; grab printed token)
    //   ./gradlew -PtearModel=true -Ptear.android=false :app:tearHost --args="127.0.0.1:19341 <token>"
    tasks.register<JavaExec>("tearHost") {
        group = "verification"
        description = "Serve the gated CloneStateMachine tear model against tear test --listen"
        val testTask = tasks.named<Test>("testDebugUnitTest")
        classpath = testTask.get().classpath
        dependsOn("compileDebugUnitTestKotlin")
        mainClass.set("com.clonetheapp.tear.CloneStateMachineModelKt")
    }
}
