plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    sourceSets.named("main") {
        java.srcDir("vendor/unrar5j")
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions.jvmTarget = "17"
}

dependencies {
    implementation(project(":core-fs"))
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    api(project(":fs-archive"))
    testImplementation(project(":fs-local"))
    testImplementation("junit:junit:4.13.2")
}

tasks.processResources {
    from("vendor/unrar5j") {
        include("LICENSE", "NOTICE")
        into("META-INF")
        rename { "$it-unrar5j" }
    }
}
