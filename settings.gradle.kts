pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "clonetheapp"
include(":core", ":app")

// Gated tear model tests (Task 9): the clone under .tear/ joins the build ONLY with
// -PtearModel=true AND the .tear/marker file (a partial clone must not pass).
// Checkouts without .tear build clean.
val tearEnabled = providers.gradleProperty("tearModel").orNull?.toBoolean() == true &&
    file(".tear/marker").isFile
if (tearEnabled) {
    // JVM host only: tear-host-android pins AGP 9.4.1 (needs Gradle 9.6+), so gated
    // invocations also pass -Ptear.android=false (propagates to the included build):
    //   ./gradlew -PtearModel=true -Ptear.android=false :app:testDebugUnitTest
    includeBuild(".tear/tear/hosts/kotlin") {
        dependencySubstitution {
            substitute(module("dev.tear:tear-host")).using(project(":tear-host"))
        }
    }
}
