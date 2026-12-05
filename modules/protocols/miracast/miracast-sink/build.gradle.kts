plugins { alias(libs.plugins.kotlin.jvm) }
apply(from = rootProject.file("gradle/jvm-conventions.gradle"))
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
java { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11; withSourcesJar() }
dependencies {
    implementation(project(":common"))
    implementation(project(":miracast-hdcp-api"))
    implementation(project(":miracast-wire"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(project(":miracast-test-source"))
    testImplementation(project(":media-ts"))
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlinx.coroutines.test)
}
tasks.test { systemProperty("xcast.repository", rootProject.projectDir.absolutePath) }
