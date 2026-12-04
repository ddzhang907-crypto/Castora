plugins { alias(libs.plugins.android.library) }

android {
    namespace = "app.castora.dlna"
    compileSdk = 37
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild.cmake { arguments += "-DANDROID_STL=c++_static"; targets += "castora_dlna_jni" }
    }
    externalNativeBuild.cmake {
        path = file("../native/CMakeLists.txt")
        version = "3.22.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies { implementation(project(":cast-core")) }
