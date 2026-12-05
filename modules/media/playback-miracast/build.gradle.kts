plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "app.castora.media.miracast"
    defaultConfig { minSdk = 24 }
}
dependencies {
    implementation(project(":cast-api"))
    implementation(project(":cast-ui-api"))
    implementation(project(":common"))
    implementation(project(":media-ts"))
    implementation(project(":miracast-wire"))
    implementation(project(":miracast-hdcp-api"))
    implementation(project(":playback-realtime"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
