plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.common.android"
    buildFeatures { viewBinding = true }
}
dependencies {
    implementation(project(":common"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
