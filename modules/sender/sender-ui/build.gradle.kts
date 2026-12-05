plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.sender.ui"
    defaultConfig { minSdk = 29 }
    buildFeatures { compose = true; viewBinding = true }
}
dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    api(project(":ui-assets"))
    implementation(project(":sender-domain"))
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
