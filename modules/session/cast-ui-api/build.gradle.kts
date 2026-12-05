plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.ui.api"
    buildFeatures { viewBinding = true }
}
dependencies {
    api(project(":ui-assets"))
    implementation(libs.androidx.appcompat)
    api(project(":cast-api"))
    testImplementation(libs.junit)
}
