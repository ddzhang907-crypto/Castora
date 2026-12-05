plugins { alias(libs.plugins.kotlin.jvm) }
apply(from = rootProject.file("gradle/jvm-conventions.gradle"))
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
dependencies {

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

java { withSourcesJar() }
