import java.net.URI
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val signingDir = providers.environmentVariable("CASTORA_SYSTEM_SIGNING_DIR").orNull?.let(::file)
    ?: rootProject.file(".signing")
val signingValues = Properties().apply {
    signingDir.resolve("signing.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
val unsignedSystemCheck = providers.gradleProperty("castoraUnsignedSystemCheck").orNull == "true"

android {
    packaging.jniLibs.pickFirsts.add("**/libc++_shared.so")
    namespace = "app.castora.receiver"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "app.castora.receiver"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    val origin = providers.gradleProperty("castoraWebOrigin").orNull.orEmpty().trimEnd('/')
    require(origin.isEmpty() || URI(origin).let {
        it.scheme == "https" && it.host != null && it.rawUserInfo == null && it.path.isNullOrEmpty() &&
            it.rawQuery == null && it.rawFragment == null
    }) { "castoraWebOrigin must be an HTTPS origin" }
    defaultConfig.buildConfigField("String", "WEB_ORIGIN", "\"" + origin + "\"")
    val platformSigning = signingConfigs.create("oemPlatform") {
        storeFile = signingDir.resolve("system.keystore")
        storePassword = signingValues.getProperty("system.storePassword")
        keyAlias = signingValues.getProperty("system.keyAlias")
        keyPassword = signingValues.getProperty("system.keyPassword")
    }
    flavorDimensions += "platform"
    productFlavors {
        create("standard") { dimension = "platform" }
        create("system") {
            dimension = "platform"
            applicationIdSuffix = ".system"
            if (!unsignedSystemCheck) signingConfig = platformSigning
        }
    }
    buildTypes {
        debug {
            signingConfig = null
            applicationIdSuffix = ".debug"
            if (origin.isEmpty()) buildConfigField("String", "WEB_ORIGIN", "\"http://127.0.0.1:8080\"")
        }
    }
    androidResources {
        generateLocaleConfig = true
        localeFilters += setOf("en", "zh-rCN")
    }
    sourceSets.getByName("androidTestSystem").assets.srcDir(rootProject.file("modules/media/media-ts/src/test/resources"))
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants(selector().withFlavor("platform" to "standard").withBuildType("debug")) {
        val debugKey = android.signingConfigs.getByName("debug")
        it.signingConfig?.setConfig(debugKey)
        it.androidTest?.signingConfig?.setConfig(debugKey)
    }
    if (unsignedSystemCheck) {
        beforeVariants(selector().withFlavor("platform" to "system").withBuildType("release")) { it.enable = false }
    }
}

dependencies {
    "systemImplementation"(project(":protocol-miracast"))
    "systemImplementation"(project(":playback-miracast"))
    "systemImplementation"(project(":miracast-hdcp-api"))
    "systemImplementation"(project(":miracast-hdcp-software"))
    "systemImplementation"(project(":miracast-sink"))
    implementation(project(":protocol-xcast"))
    implementation(project(":protocol-webcast"))
    implementation(project(":webcast-api"))
    implementation(project(":cast-api"))
    implementation(project(":cast-ui-api"))
    implementation(project(":playback-realtime"))
    implementation(project(":playback-webrtc"))
    implementation(project(":common"))
    implementation(project(":common-android"))
    implementation(project(":cast-core"))
    implementation(project(":protocol-dlna"))
    implementation(project(":protocol-airplay"))
    implementation(project(":cast-media"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.tv.material)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.android.test.runner)
    "androidTestSystemImplementation"(project(":miracast-test-source"))
    "androidTestSystemImplementation"(project(":miracast-wire"))
    "androidTestSystemImplementation"(project(":media-ts"))
    "androidTestSystemImplementation"(libs.androidx.test.core)
}
