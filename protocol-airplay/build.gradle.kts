plugins { alias(libs.plugins.android.library) }

android {
    namespace = "app.castora.airplay"
    compileSdk = 37
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild.cmake {
            arguments += "-DANDROID_STL=c++_static"
            targets += "castora_airplay_jni"
        }
    }
    externalNativeBuild.cmake { path = file("../native/CMakeLists.txt"); version = "3.22.1" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    implementation(project(":cast-core"))
    debugImplementation(libs.tink.android)
    androidTestImplementation(libs.android.test.runner)
}
