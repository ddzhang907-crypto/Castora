plugins { alias(libs.plugins.android.library) }

android {
    namespace = "app.castora.media"
    compileSdk = 37
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(project(":cast-core"))
    implementation(project(":common-android"))
    implementation(project(":audio-output"))
    implementation(libs.media3.player)
    implementation(libs.media3.hls)
    implementation(libs.media3.http)
    testImplementation(libs.junit)
}
