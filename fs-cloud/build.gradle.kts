plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":core-fs"))
    implementation(libs.okhttp)
    implementation(libs.bcprov.jdk18on)
    compileOnly(libs.json)
    testImplementation(libs.json)
    testImplementation("junit:junit:4.13.2")
}
