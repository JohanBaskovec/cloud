// For GitHub Actions: Maven Central refuses some of GitHub's shared machines, so
// its libraries come from Google's public copy first. Put in ~/.gradle/init.d/.
val mirror = "https://maven-central.storage-download.googleapis.com/maven2/"

beforeSettings {
    pluginManagement.repositories { maven(mirror) }
    @Suppress("UnstableApiUsage")
    dependencyResolutionManagement.repositories { maven(mirror) }
}
// Robolectric downloads Android itself, when the tests run.
allprojects {
    tasks.withType<Test>().configureEach { systemProperty("robolectric.dependency.repo.url", mirror) }
}
