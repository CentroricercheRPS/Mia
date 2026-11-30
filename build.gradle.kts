import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

group = "it.rps.mia"
version = "0.1.0"

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

dependencies {
    implementation(libs.billionaire)
    implementation(libs.clikt)
    implementation(libs.kaml)
    implementation(libs.serialization.json)
    implementation(libs.jmustache)
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("mia.MainKt")
    applicationName = "mia"
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-Djava.awt.headless=true", "--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("java.awt.headless", "true")
    providers.gradleProperty("mia.screenshots").orNull?.let { systemProperty("mia.screenshots", it) }
}
