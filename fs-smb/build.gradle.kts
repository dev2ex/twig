plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

android {
    namespace = "com.twig.fs.smb"
    compileSdk = 34
    buildToolsVersion = "36.1.0"
    ndkVersion = "26.1.10909125"

    defaultConfig {
        minSdk = 24

        ndk {
            // Size-first: only 64-bit mainstream ABIs; add armeabi-v7a/x86 if broader coverage is needed
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments("-DANDROID_STL=none")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-fs"))
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    System.getenv("TWIG_SMB_NATIVE_DIR")?.let { systemProperty("java.library.path", it) }
    if (!System.getenv("TWIG_SMB_EDIT_TEST_HOST").isNullOrBlank()) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("SMB editor tests use an external disposable share") { true }
    }
    if (!System.getenv("TWIG_SMB1_TEST_HOST").isNullOrBlank()) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("SMB1 live tests depend on an external fixture") { true }
    }
}
