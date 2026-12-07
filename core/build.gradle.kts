plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(libs.apksig)
    implementation(libs.apkzlib)
    testImplementation(libs.junit)
}
tasks.test { testLogging { events("passed", "failed"); showStandardStreams = true } }
tasks.register("probeClasspath") {
    doLast { println(configurations.testRuntimeClasspath.get().asPath) }
}
