plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.webcast.protocol"
    defaultConfig { minSdk = 24; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
}
val sharedFixtures = rootProject.file("services/webcast/contracts")
tasks.withType<Test>().configureEach {
    inputs.dir(sharedFixtures)
    systemProperty("webcast.contracts", sharedFixtures.absolutePath)
}
dependencies {
    implementation(project(":webcast-api"))
    implementation(project(":cast-api"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
