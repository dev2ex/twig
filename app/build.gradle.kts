import com.android.build.api.artifact.SingleArtifact
import java.util.Properties
import org.gradle.api.file.FileSystemOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Release signing: the key **never goes into the repo**; it's read from
// keystore.properties (path / passwords in AGENTS.local.md).
// If the file is missing -> release produces an **unsigned APK**, not a silent
// fallback to the debug key.
// ★ The debug key is the AOSP public one; anyone can sign an APK that
//   installs over the official one, so a silent fallback would bury that
//   trap again with no warning.
//   An unsigned APK is exactly what F-Droid wants (it signs its own, or does
//   a reproducible-build comparison).
// ★ The `import java.util.Properties` at the top cannot be omitted: in the
//   Kotlin DSL `java` resolves to Gradle's java extension, so writing
//   `java.util.Properties` inline fails with "Unresolved reference: util".
val keystoreProps = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

// When a dev branch wants the test build to **install straight over** the
// previous one (instead of uninstall + reinstall each time), sign it with the
// debug key: set `debugSign=true` in the gitignored local.properties, or pass
// `-PdebugSign=true` on the command line.
// ★ This flag has a history: previously the dev branch achieved the same
//   thing by **deleting the entire signing block above**, and git only saw
//   "dev removed these lines". When dev was merged into master the real
//   signing setup on master got **silently deleted** too — no conflict, no
//   warning. Moving the choice into a gitignored file means this file is
//   identical on both branches and merges have nothing to clobber.
// ★ findProperty reads gradle.properties and `-P` args, **not** local.properties
//   (that's AGP's own file), so the latter has to be read explicitly.
val debugSign = (
    project.findProperty("debugSign") as String?
        ?: rootProject.file("local.properties").takeIf { it.exists() }?.let { f ->
            Properties().apply { f.inputStream().use { load(it) } }.getProperty("debugSign")
        }
    )?.lowercase()?.toBooleanStrictOrNull()

// Default assembleFullRelease keeps producing the one fat APK with arm64-v8a +
// x86_64 (documented in AGENTS.md). Pass -PabiSplit=true to instead get three
// separate per-ABI APKs (armeabi-v7a too) for size/compatibility comparison —
// see splits { abi {} } below.
val abiSplit = (project.findProperty("abiSplit") as String?)?.toBoolean() == true
// Release packaging can request just one architecture instead of rebuilding every split.
val buildAbis = providers.gradleProperty("abis").map { it.split(',') }.getOrElse(
    if (abiSplit) listOf("armeabi-v7a", "arm64-v8a", "x86_64") else listOf("arm64-v8a", "x86_64"),
)
require(buildAbis.isNotEmpty() && buildAbis.all { it in setOf("armeabi-v7a", "arm64-v8a", "x86_64") }) {
    "abis must be a comma-separated list of armeabi-v7a, arm64-v8a or x86_64"
}

val nfsEnabled = providers.gradleProperty("withNfs").map { it.toBooleanStrict() }.getOrElse(true)

// Optional translation filter, e.g. -Planguages=zh or -Planguages=en,ja.
// Use Android resource qualifiers (pt-rBR, b+zh+Hant); unqualified resources
// (including the default English strings) always remain as the fallback.
val languages = providers.gradleProperty("languages").orNull?.let { value ->
    value.split(',').map { it.trim() }.also { locales ->
        require(locales.all { it.matches(Regex("[a-z]{2,3}(-r([A-Z]{2}|[0-9]{3}))?|b\\+[a-z]{2,3}(\\+[A-Za-z0-9]{2,8})*")) }) {
            "Invalid -Planguages: use comma-separated Android locale qualifiers, e.g. en,zh,pt-rBR,b+zh+Hant"
        }
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

android {
    namespace = "com.twig.app"
    compileSdk = 36
    buildToolsVersion = "36.1.0"
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.twig.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 345
        versionName = "1.21.0-preview.1"
        vectorDrawables.useSupportLibrary = true
        languages?.let { resourceConfigurations += it }
        // AGP rejects having both `ndk.abiFilters` and `splits.abi` set at once, so
        // this only applies for the normal (non-split) build; -PabiSplit=true picks its
        // ABIs from `splits { abi {} }` below instead.
        if (!abiSplit) {
            // Same as fs-smb / fs-zstd: prevent the ffmpeg decoder from dragging in v7a/x86 .so too
            ndk { abiFilters += buildAbis }
        }
        // libtwigpty: PTY allocation inside the privileged process (see cpp/twigpty.c top comment)
        externalNativeBuild { cmake { arguments("-DANDROID_STL=none") } }
    }

    // Distribution channels use separate RAR backends so F-Droid can exclude junrar.
    flavorDimensions += "distribution"
    productFlavors {
        register("full") { dimension = "distribution"; isDefault = true }
        register("libre") { dimension = "distribution" }
    }

    listOf("full", "libre").forEach { flavor ->
        sourceSets.getByName(flavor) {
            java.srcDir(if (nfsEnabled) "src/withNfs/kotlin" else "src/withoutNfs/kotlin")
            if (nfsEnabled) res.srcDir("src/withNfs/res")
        }
    }

    signingConfigs {
        if (keystoreProps != null) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (debugSign == false) {
                signingConfig = keystoreProps?.let { signingConfigs.getByName("release") }
            }
        }
        release {
            isMinifyEnabled = true          // R8 code obfuscation / shrinking
            isShrinkResources = true        // resource shrinking
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (debugSign == true) signingConfigs.getByName("debug")
            else keystoreProps?.let { signingConfigs.getByName("release") }
        }
        create("fast") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += "release"
        }
    }

    // Size optimisation: AAB split by ABI / density / language — users download only what their device needs
    bundle {
        abi { enableSplit = true }
        density { enableSplit = true }
        language { enableSplit = true }
    }

    // Per-ABI APK splits, opt-in via -PabiSplit=true (2026-09-11, evaluation build):
    // emits one APK per ABI (armeabi-v7a included) instead of the default fat APK, so
    // the variants can be installed/compared side by side. isUniversalApk stays false —
    // there is no fourth "everything" APK, only the three per-ABI ones.
    splits {
        abi {
            isEnable = abiSplit
            reset()
            if (abiSplit) include(*buildAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        viewBinding = true
        aidl = true // ITwigPrivService for the privileged helper
    }

    testOptions {
        // Robolectric needs to read res/ (layouts, strings) to run
        unitTests.isIncludeAndroidResources = true
        // Release suites load many SDK sandboxes; recycle workers before they exhaust the heap.
        unitTests.all {
            // Robolectric needs JDK 21 for Android 16 (API 36). App bytecode remains at 17.
            it.javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
            it.maxHeapSize = "1024m"
            it.forkEvery = 12
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true // required by the jellyfin ffmpeg decoder
    }

    // ★ AGP puts a "Dependency metadata" blob in the APK signing block by default —
    // an encrypted-for-Google inventory of the libraries used, meant for Play Console
    // vulnerability scanning. F-Droid's scanner rejects it outright ("found extra
    // signing block 'Dependency metadata'"), which is right: nobody outside Google can
    // read it, so it is opaque binary content nobody can review. It is 5.8 KB here and
    // worth nothing to a build distributed anywhere but Play.
    // Check with: unzip -p app.apk | ... or read the signing block IDs; 0x504b4453 is
    // this one, and it should simply be absent.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "DebugProbesKt.bin",
            "kotlin-tooling-metadata.json",
            // signature files of bcprov etc. and multi-version stubs
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
            "META-INF/BC*",
            "META-INF/LICENSE.md",
            "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            "META-INF/DEPENDENCIES",
            "META-INF/INDEX.LIST",
        )
        // ★ libtermux.so is built from vendored source (src/main/cpp/termux/),
        // not taken from the terminal-emulator AAR. Every published Termux build
        // is 4 KB-aligned, and Android 15 refuses to map such a library instead
        // of just running it slower, so the terminal would crash on a 16 KB
        // device. pickFirst rather than exclude: the pattern would otherwise
        // match our own output too. Which copy actually shipped is checkable —
        // ours links at 0x4000:
        //   readelf -lW libtermux.so | grep LOAD
        // Drop this, the cpp/termux directory and its CMake target together,
        // once upstream ships an aligned build.
        jniLibs.pickFirsts += "**/libtermux.so"
    }
}

abstract class StripPdfBoxAssets : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val input: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun stripPdfBoxAssets() {
        files.sync {
            from(input)
            into(output)
            // Twig only reads COS dictionaries from PDFBox. Canvas draws the annotations.
            exclude("com/tom_roush/**")
        }
    }
}

androidComponents {
    onVariants { variant ->
        val stripAssets = tasks.register<StripPdfBoxAssets>(
            "strip${variant.name.replaceFirstChar { it.uppercaseChar() }}PdfBoxAssets",
        )
        variant.artifacts.use(stripAssets)
            .wiredWithDirectories(StripPdfBoxAssets::input, StripPdfBoxAssets::output)
            .toTransform(SingleArtifact.ASSETS)
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    constraints {
        // media3-common 1.9.0 still pins Guava 33.3.1-android (CVE-2026-102554).
        implementation(libs.guava)
    }

    implementation(project(":core-fs"))
    implementation(project(":fs-local"))
    implementation(project(":fs-archive"))
    "fullImplementation"(project(":fs-archive-rar"))
    "libreImplementation"(project(":fs-archive-unrar5j"))
    implementation(project(":fs-cloud"))
    implementation(project(":fs-network"))
    implementation(libs.okhttp) // Already shipped by fs-network; website downloads share its TLS policy.
    implementation(project(":fs-smb"))
    if (nfsEnabled) implementation(project(":fs-nfs"))
    implementation(project(":fs-restic"))
    implementation(project(":fs-zstd"))
    implementation(project(":git-lite"))

    // Static SVG rendering; shared by the viewer, image comparison and thumbnails.
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
        exclude(group = "org.bouncycastle")
    }
    implementation(libs.bcpkix.jdk18on)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // SSH terminal: Termux terminal emulator + render view (GPLv3, in-tree)
    implementation("com.github.termux.termux-app:terminal-view:v0.118.3")
    implementation("com.github.termux.termux-app:terminal-emulator:v0.118.3")

    // Media playback: ExoPlayer (own demuxer, full MKV/MP4) + ffmpeg audio software decode (AC3/EAC3/DTS/TrueHD, etc.)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.jellyfin.media3.ffmpeg)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // Shizuku: run a process under shell (uid 2000), so we can read Android
    // 11+ /Android/data and /Android/obb without root — those two directories
    // are unreachable even with MANAGE_EXTERNAL_STORAGE.
    // ★ One of the few places we don't hand-write: the core is an AIDL
    //   interface plus a custom ContentProvider protocol, and copying it
    //   verbatim is fragile across versions, while the two packages total
    //   only a few dozen KB.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // scrypt for backup / password encryption (see secure/Secrets.kt).
    // ★ APK delta is 0: bcprov is already bundled via :fs-restic / :fs-network;
    //   this just exposes it to :app at compile time.
    implementation(libs.bcprov.jdk18on)

    // XAPK packing, tree-key codec, sort rules etc. — pure JVM unit tests
    testImplementation("junit:junit:4.13.2")
    // Real restic fixtures in JVM UI tests use this decoder instead of Android JNI.
    testImplementation(libs.aircompressor)

    // Unit tests for Android-bound classes like PaneViewModel (see PaneViewModelRestoreTest):
    // - robolectric provides a **real** Android framework implementation inside
    //   plain JVM tests (android.jar is full of Stub!-throwing shells — you
    //   can't construct an AndroidViewModel or read SharedPreferences against it);
    // - coroutines-test swaps Dispatchers.Main and provides virtual time, so
    //   we can deterministically drain the coroutines queued on viewModelScope
    //   before asserting.
    // Both are testImplementation only — never shipped in the APK.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
