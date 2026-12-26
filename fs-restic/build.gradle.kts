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
    implementation(libs.bcprov.jdk18on) // scrypt (same source as sshj, deduplicate)

    // org.json: Android bundles it at runtime; the compile and unit-test classpaths provide it themselves
    compileOnly(libs.json)
    testImplementation(project(":fs-local"))
    testImplementation(libs.json)
    testImplementation(libs.aircompressor) // pure-Java zstd for tests (usable on the JVM)
    testImplementation("junit:junit:4.13.2")
}
