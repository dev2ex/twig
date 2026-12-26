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
    implementation(libs.commons.net) // pure-Java FTP, no .so
    implementation(libs.sshj)        // SFTP (pure Java, includes BouncyCastle)
    implementation(libs.bcprov.jdk18on) // explicit reference: replaces Android's stripped BC at runtime
    implementation(libs.okhttp)      // WebDAV / S3 / Jellyfin (hand-written REST, no heavy SDK)

    // org.json ships with Android at runtime; the compile and unit-test classpaths provide it themselves (Jellyfin REST responses)
    compileOnly(libs.json)

    testImplementation(project(":fs-local"))
    testImplementation(project(":fs-archive"))
    testImplementation(libs.commons.compress)
    testImplementation(libs.ftpserver.core) // embedded FTP server
    testImplementation(libs.sshd.sftp)      // embedded SFTP server (Apache MINA)
    testImplementation(libs.mockwebserver)  // WebDAV / Jellyfin mock server
    testImplementation(libs.json)
    testImplementation("junit:junit:4.13.2")
}
