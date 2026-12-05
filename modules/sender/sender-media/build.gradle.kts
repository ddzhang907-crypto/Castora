plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.sender.media"
    defaultConfig { minSdk = 29 }
}
dependencies { implementation(project(":sender-domain")); implementation(libs.kotlinx.coroutines.android); testImplementation(libs.junit) }
