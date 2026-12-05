plugins { alias(libs.plugins.kotlin.jvm) }
apply(from = rootProject.file("gradle/jvm-conventions.gradle"))
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
dependencies {
    implementation(project(":miracast-hdcp-api"))
    implementation(project(":miracast-wire"))
    testImplementation(libs.junit)
}
tasks.test { systemProperty("hdcp.identity", rootProject.layout.buildDirectory.dir("harness/hdcp-test-identities").get().asFile.absolutePath) }
