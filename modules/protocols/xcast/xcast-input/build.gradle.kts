plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.input"
    defaultConfig { minSdk = 24; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
}
dependencies {
    api(project(":xcast-wire"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
