import java.security.MessageDigest

plugins { alias(libs.plugins.android.library) }
apply(from = rootProject.file("gradle/android-library-conventions.gradle"))
android {
    namespace = "com.echo.xcast.audio"
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildFeatures { prefab = true }
}
dependencies { implementation(libs.oboe); testImplementation(libs.junit) }

val oboeArchive by configurations.creating { isTransitive = false }
dependencies { oboeArchive(libs.oboe) }
val verifyOboe by tasks.registering {
    val provenance = file("third_party/oboe.json")
    val archives = objects.fileCollection().from(oboeArchive)
    inputs.file(provenance)
    inputs.files(archives)
    doLast {
        val metadata = groovy.json.JsonSlurper().parse(provenance) as Map<*, *>
        val archive = archives.singleFile
        check(archive.name == metadata["file"]) { "Oboe version differs from reviewed provenance" }
        val actual = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actual == metadata["sha256"]) { "Oboe artifact checksum mismatch" }
    }
}
tasks.named("preBuild") { dependsOn(verifyOboe) }
