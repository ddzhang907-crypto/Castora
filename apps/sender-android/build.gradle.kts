plugins { alias(libs.plugins.android.application) }

android {
    packaging.jniLibs.pickFirsts.add("**/libc++_shared.so")
    namespace = "com.echo.xcast.sender"
    compileSdk { version = release(37) }
    ndkVersion = "29.0.14206865"
    defaultConfig {
        applicationId = "app.castora.sender"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildTypes { debug { applicationIdSuffix = ".debug" } }
    buildFeatures { viewBinding = true; buildConfig = true }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
}

androidComponents.onVariants { variant ->
    variant.sources.kotlin?.addStaticSourceDirectory("../../sdk/sender/src/main/java")
    variant.sources.res?.addStaticSourceDirectory("../../sdk/sender/src/main/shared-res")
}

dependencies {
    implementation(project(":sender-domain"))
    implementation(project(":sender-media"))
    implementation(project(":sender-ui"))
    implementation(project(":common"))
    implementation(project(":common-android"))
    implementation(project(":xcast-wire"))
    implementation(project(":xcast-input"))
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
