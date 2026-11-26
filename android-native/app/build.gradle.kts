plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Every sync candidate must include generated bindings and a real native
// engine. No simulated-engine build is admitted; see ../README.md.
val hasEngineBindings = fileTree("src/main/java/uniffi") { include("**/*.kt") }.files.isNotEmpty()

// The native-only candidate has no embedded browser runtime yet. Include
// the actual product license and inherited third-party notices alongside
// the existing font license, without implying that the runtime is shipped.
val legalAssets = layout.buildDirectory.dir("generated/bkcut-legal-assets")
val productLicense = rootProject.file("../LICENSE")
val productNotices = rootProject.file("../THIRD_PARTY_NOTICES.md")
val stageLegalAssets by tasks.registering(Sync::class) {
    from(productLicense) { rename { "BK-CUT-LICENSE.txt" } }
    from(productNotices)
    into(legalAssets.map { it.dir("licenses") })
    doFirst {
        for (source in listOf(productLicense, productNotices)) {
            if (!source.isFile || source.length() == 0L) {
                throw GradleException("Missing required distribution notice: ${source.name}")
            }
        }
    }
}

// The version is the workspace's (src/Cargo.toml), as every other build of
// Concat reads it. The version code continues the one the Slint app's
// packager gave every release (1 << 24, then major, minor and patch a byte
// each: 0.2.12 is 16777740). The isolated application ID is distinct.
val concatVersion: String = Regex("""(?m)^version\s*=\s*"([^"]+)"""")
    .find(rootProject.file("../src/Cargo.toml").readText())
    ?.groupValues?.get(1)
    ?: throw GradleException("no version in src/Cargo.toml")
val concatVersionCode: Int = concatVersion.substringBefore('-').split('.').map { it.toInt() }
    .let { (major, minor, patch) -> (1 shl 24) + (major shl 16) + (minor shl 8) + patch }

// The ABIs to package: the phones' arm64 unless told otherwise
// (-Pabis=arm64-v8a,x86_64 for an emulator on an x86_64 runner).
val abis: List<String> = (findProperty("abis") as String? ?: "arm64-v8a").split(',').map { it.trim() }

android {
    namespace = "app.concat.editor"
    compileSdk = 35
    // Match the validated SDK tools used for packaging and alignment checks.
    buildToolsVersion = "35.0.0"
    // The NDK the engine is built with; AGP strips the .so's symbols with it.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        // Temporary isolated sync identity only. Never replaces the historical or official app.
        applicationId = "com.beyondchenlin.bkcut.synctest"
        minSdk = 26
        targetSdk = 35
        versionCode = concatVersionCode
        versionName = concatVersion
        ndk { abiFilters += abis }
        buildConfigField("boolean", "ENGINE_BINDINGS", hasEngineBindings.toString())
        // Fixed compile-time gate: no production account or public gallery writes.
        buildConfigField("boolean", "ISOLATED_SYNC_BUILD", "true")
        // CI's emulator build only (-Psmoke=true): exports a pushed clip on
        // launch, see Smoke.kt. The APK that ships never carries it.
        buildConfigField("boolean", "SMOKE", (findProperty("smoke") == "true").toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key here; a release's APK is signed over
            // again with the repository's key in CI (mobile.yml).
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            if (hasEngineBindings) java.srcDir("src/native/java")
            assets.srcDir(legalAssets)
        }
    }

    packaging {
        // Compressed in the APK, as cargo-apk packs the Slint app's, so the
        // two sizes compare like for like. (AGP's default stores them
        // uncompressed for mmap, which is a bigger download.)
        jniLibs.useLegacyPackaging = true
        // Keep exact verified engine/runtime bytes in this isolated test package.
        jniLibs.keepDebugSymbols += setOf("**/libconcat_mobile.so", "**/libc++_shared.so", "**/libonnxruntime.so")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // UniFFI's Kotlin calls the engine through JNA.
    implementation("net.java.dev.jna:jna:5.15.0@aar")
}

// All sync test variants require real generated bindings and a native library
// for every selected ABI. A fake engine is never a valid acceptance build.
tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(stageLegalAssets)
    doFirst {
        if (!hasEngineBindings) {
            throw GradleException("BK CUT requires generated native engine bindings")
        }
        for (abi in abis) {
            val engine = file("src/main/jniLibs/$abi/libconcat_mobile.so")
            if (!engine.isFile || engine.length() == 0L) {
                throw GradleException("Missing real native engine for $abi")
            }
        }
    }
}

// The intermediate identity must never produce a formal release APK.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst { throw GradleException("BK CUT sync candidate release packaging is blocked") }
}
