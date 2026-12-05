import java.security.MessageDigest

plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.webrtc"
    defaultConfig { minSdk = 24; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"; consumerProguardFiles("consumer-rules.pro") }
}
val sdkDirectory = rootProject.layout.projectDirectory.dir("third_party/webrtc")
val sdkMetadataText = providers.fileContents(layout.projectDirectory.file("third_party/webrtc.json")).asText.get()
val sdkMetadata = groovy.json.JsonSlurper().parseText(sdkMetadataText) as Map<*, *>
val sdkVersion = sdkMetadata["maven_version"] as? String ?: "96cd2797660e-unbuilt"
val sdkAar = sdkDirectory.file("maven/com/echo/thirdparty/webrtc/$sdkVersion/webrtc-$sdkVersion.aar")
dependencies {
    implementation(project(":audio-output"))
    implementation(project(":webcast-api"))
    implementation(project(":cast-api"))
    implementation(project(":cast-ui-api"))
    implementation(project(":common-android"))
    implementation(libs.kotlinx.coroutines.android)
    implementation("com.echo.thirdparty:webrtc:$sdkVersion")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
abstract class VerifyWebRtcSdk : DefaultTask() {
    @get:InputFile abstract val aar: RegularFileProperty
    @get:InputFile abstract val provenance: RegularFileProperty
    @get:InputFile abstract val reviewed: RegularFileProperty
    @get:InputFile abstract val mirrorPatch: RegularFileProperty
    @TaskAction fun verify() {
        val metadata = groovy.json.JsonSlurper().parse(provenance.get().asFile) as Map<*, *>
        check(metadata["revision"] == "96cd2797660e56c0cdb7ae4946e9fc32d56ea7cf") { "Unreviewed WebRTC source revision" }
        val actual = MessageDigest.getInstance("SHA-256").digest(aar.get().asFile.readBytes()).joinToString("") { "%02x".format(it) }
        check(actual == (metadata["sha256"] as Map<*, *>)["libwebrtc.aar"]) { "WebRTC AAR checksum mismatch" }
        val approved = groovy.json.JsonSlurper().parse(reviewed.get().asFile) as Map<*, *>
        check(actual == approved["aar_sha256"]) { "WebRTC binary is not the reviewed artifact" }
        check(approved["maven_version"] == "96cd2797660e-${actual.take(12)}") { "WebRTC Maven version does not identify the reviewed binary" }
        val patch = MessageDigest.getInstance("SHA-256").digest(mirrorPatch.get().asFile.readBytes()).joinToString("") { "%02x".format(it) }
        check(patch == metadata["mirror_script_sha256"] && patch == approved["mirror_script_sha256"]) {
            "WebRTC mirror patch changed; rebuild and import the pinned SDK before assembling the APK"
        }
    }
}
val verifyWebRtc = tasks.register<VerifyWebRtcSdk>("verifyWebRtc") {
    aar.set(sdkAar)
    provenance.set(sdkDirectory.file("provenance.json"))
    reviewed.set(layout.projectDirectory.file("third_party/webrtc.json"))
    mirrorPatch.set(rootProject.layout.projectDirectory.file("tools/lib/webcast/webrtc_mirror.py"))
}
tasks.named("preBuild") { dependsOn(verifyWebRtc) }

abstract class CopyWebRtcNotices : DefaultTask() {
    @get:InputFiles abstract val notices: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @TaskAction fun copy() {
        val directory = outputDirectory.get().dir("licenses/webrtc").asFile
        directory.mkdirs()
        notices.files.forEach { it.copyTo(directory.resolve(it.name), overwrite = true) }
    }
}
val copyWebRtcNotices = tasks.register<CopyWebRtcNotices>("copyWebRtcNotices") {
    dependsOn(verifyWebRtc)
    notices.from(listOf("LICENSE", "LICENSE.md", "PATENTS", "AUTHORS").map { sdkDirectory.file(it) })
    outputDirectory.set(layout.buildDirectory.dir("generated/webRtcNotices"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(copyWebRtcNotices) { it.outputDirectory }
}
