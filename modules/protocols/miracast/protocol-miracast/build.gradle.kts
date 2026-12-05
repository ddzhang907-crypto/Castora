plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.miracast"
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 24
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildFeatures { buildConfig = true }
    buildTypes {
        debug {
            val tcp = providers.gradleProperty("miracastTcpPolicy").orElse("FAST_RETRY").get()
            val capabilities = providers.gradleProperty("miracastCapabilities").orElse("STANDARD").get()
            require(tcp in listOf("LEGACY", "SUSTAINED", "FAST_RETRY"))
            require(capabilities in listOf("STANDARD", "EXPLICIT_NONE", "PREFER_720P"))
            buildConfigField("String", "TCP_POLICY", "\"$tcp\"")
            buildConfigField("String", "CAPABILITIES", "\"$capabilities\"")
            buildConfigField("boolean", "EARLY_IP",
                providers.gradleProperty("miracastEarlyIp").orElse("true").get().toBooleanStrict().toString())
            buildConfigField("boolean", "TRACE_RTSP",
                providers.gradleProperty("miracastTraceRtsp").orElse("false").get().toBooleanStrict().toString())
        }
        release {
            buildConfigField("String", "TCP_POLICY", "\"FAST_RETRY\"")
            buildConfigField("String", "CAPABILITIES", "\"STANDARD\"")
            buildConfigField("boolean", "EARLY_IP", "true")
            buildConfigField("boolean", "TRACE_RTSP", "false")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
dependencies {
    implementation(project(":miracast-hdcp-api"))
    implementation(project(":cast-api"))
    implementation(project(":common"))
    implementation(project(":common-android"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    implementation(project(":miracast-sink"))
    implementation(project(":miracast-wire"))
}
