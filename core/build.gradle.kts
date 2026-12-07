plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(libs.apksig)
    implementation(libs.apkzlib)
    testImplementation(libs.junit)
    // apkzlib exposes Guava in mergeFrom's API but declares it runtime-only.
    testImplementation("com.google.guava:guava:33.3.1-jre")
}
tasks.test { testLogging { events("passed", "failed"); showStandardStreams = true } }
tasks.register("probeClasspath") {
    doLast { println(configurations.testRuntimeClasspath.get().asPath) }
}
