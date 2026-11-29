import groovy.json.JsonOutput
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Every sync candidate must include generated bindings and a real native
// engine. No simulated-engine build is admitted; see ../README.md.
val hasEngineBindings = fileTree("src/main/java/uniffi") { include("**/*.kt") }.files.isNotEmpty()
val runtimeHostProbe = findProperty("runtimeHostProbe") == "true"

// Include the original runtime's license companions alongside the product and font licenses.
val legalAssets = layout.buildDirectory.dir("generated/bkcut-legal-assets")
val productLicense = rootProject.file("../LICENSE")
val productNotices = rootProject.file("../THIRD_PARTY_NOTICES.md")
val runtimeDist = rootProject.file("../src/agent-runtime/dist")
val runtimeLicense = runtimeDist.resolve("PI-LICENSE.txt")
val runtimeSource = runtimeDist.resolve("android-assets/licenses/PI-SOURCE.txt")
val runtimeSdkNotice = runtimeDist.resolve("PI-MCP-THIRD-PARTY-NOTICES/modelcontextprotocol-typescript-sdk.txt")
val stageLegalAssets by tasks.registering(Sync::class) {
    from(productLicense) { rename { "BK-CUT-LICENSE.txt" } }
    from(productNotices)
    from(runtimeLicense)
    from(runtimeSource)
    from(runtimeSdkNotice) { into("PI-MCP-THIRD-PARTY-NOTICES") }
    into(legalAssets.map { it.dir("licenses") })
    doFirst {
        for (source in listOf(productLicense, productNotices, runtimeLicense, runtimeSource, runtimeSdkNotice)) {
            if (!source.isFile || source.length() == 0L) {
                throw GradleException("Missing required distribution notice: ${source.name}")
            }
        }
    }
}

// Build effective mobile strings from the same reviewed desktop catalogue.
val mobileLocaleAssets = layout.buildDirectory.dir("generated/bkcut-mobile-locales")
val localeBase = rootProject.file("../src/crates/concat/locales")
val localeOverlay = rootProject.file("../src/crates/concat/product-locales/overlay.json")
val stageMobileLocaleAssets by tasks.registering {
    inputs.dir(localeBase)
    inputs.file(localeOverlay)
    outputs.dir(mobileLocaleAssets)
    doLast {
        val product = JsonSlurper().parse(localeOverlay, "UTF-8") as Map<*, *>
        check(product["schema"] == 1)
        val deltas = product["locales"] as Map<*, *>
        val out = mobileLocaleAssets.get().asFile.resolve("bkcut-locales")
        out.mkdirs()
        val names = linkedMapOf<String, String>()
        for (file in localeBase.listFiles()!!.filter { it.extension == "json" }.sortedBy { it.name }) {
            val code = file.nameWithoutExtension
            val base = JsonSlurper().parse(file, "UTF-8") as Map<*, *>
            val name = (base["_"] as Map<*, *>)["name"] as String
            val values = linkedMapOf<String, String>()
            for ((key, value) in base) {
                if (key == "_") continue
                check(key is String && value is String) { "Invalid locale value: $code/$key" }
                values[key] = value
            }
            val delta = deltas[code] as? Map<*, *>
            if (delta != null) {
                for ((key, value) in delta["added"] as Map<*, *>) {
                    check(key is String && value is String && !values.containsKey(key)) { "Locale addition collision: $code/$key" }
                    values[key] = value
                }
                for ((key, value) in delta["overrides"] as Map<*, *>) {
                    val replacement = value as Map<*, *>
                    check(key is String && values[key] == replacement["from"]) { "Locale override requires review: $code/$key" }
                    values[key] = replacement["to"] as String
                }
                for ((key, value) in delta["removed"] as Map<*, *>) {
                    check(key is String && values[key] == value) { "Locale removal requires review: $code/$key" }
                    values.remove(key)
                }
            }
            names[code] = name
            out.resolve("$code.json").writeText(JsonOutput.toJson(values), Charsets.UTF_8)
        }
        check(names.size == 27 && names.containsKey("en") && names.containsKey("zh-Hans")) { "Locale inventory changed; review required" }
        out.resolve("index.json").writeText(JsonOutput.toJson(names), Charsets.UTF_8)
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

// Product identity is explicit; optimisation or a release task never selects it.
val productIdentity = (findProperty("bkcutIdentity") as String? ?: "isolated")
if (productIdentity !in setOf("isolated", "production")) {
    throw GradleException("bkcutIdentity must be isolated or production")
}
val isolatedIdentity = productIdentity == "isolated"
if (!isolatedIdentity && (runtimeHostProbe || findProperty("smoke") == "true")) {
    throw GradleException("Production identity cannot run probes or automatic smoke edits")
}
val productApplicationId = if (isolatedIdentity) "com.beyondchenlin.bkcut.synctest" else "com.beyondchenlin.bkcut"
val productDataDirectory = if (isolatedIdentity) "app.concat.editor" else "com.beyondchenlin.bkcut"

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
        // Isolated unless the production identity is explicitly selected.
        applicationId = productApplicationId
        if (runtimeHostProbe) testInstrumentationRunner = "app.concat.editor.BKRuntimeHostInstrumentation"
        minSdk = 26
        targetSdk = 35
        versionCode = concatVersionCode
        versionName = concatVersion
        ndk { abiFilters += abis }
        buildConfigField("boolean", "ENGINE_BINDINGS", hasEngineBindings.toString())
        // Compile-time identity, paired with the separately built native library.
        buildConfigField("boolean", "ISOLATED_SYNC_BUILD", isolatedIdentity.toString())
        buildConfigField("String", "PRODUCT_DATA_DIRECTORY", "\"$productDataDirectory\"")
        // CI's emulator build only (-Psmoke=true): exports a pushed clip on
        // launch, see Smoke.kt. The APK that ships never carries it.
        buildConfigField("boolean", "SMOKE", (findProperty("smoke") == "true").toString())
        buildConfigField("boolean", "STARTUP_TRACE", (findProperty("startupTrace") == "true").toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key here; a release's APK is signed over
            // again with the repository's key in CI (mobile.yml).
            signingConfig = signingConfigs.getByName("debug")
        }
        // Performance verification only: same isolated identity/data/signature,
        // optimized non-debuggable bytecode, never a formal product release.
        create("performance") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            versionNameSuffix = "-performance"
            matchingFallbacks += listOf("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-performance.pro")
            buildConfigField("boolean", "SMOKE", "false")
            buildConfigField("boolean", "STARTUP_TRACE", "true")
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
        if (runtimeHostProbe) {
            getByName("debug").java.srcDir("src/runtimeProbe/java")
            getByName("androidTest").java.srcDir("src/runtimeProbeTest/java")
        }
        getByName("main") {
            if (hasEngineBindings) java.srcDir("src/native/java")
            assets.srcDir(legalAssets)
            assets.srcDir(mobileLocaleAssets)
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
    dependsOn(stageLegalAssets, stageMobileLocaleAssets)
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

// A separate task still runs when AGP skips a variant's own pre-build task.
// No outputs: every requested debug/test package must revalidate identity.
val verifyIsolatedDebugIdentity by tasks.registering {
    group = "verification"
    description = "Require the isolated identity before any debug-signed package"
    doLast {
        check(isolatedIdentity && android.defaultConfig.applicationId == "com.beyondchenlin.bkcut.synctest") {
            "Debug packaging must retain the isolated application identity; production identity cannot use a test signature"
        }
    }
}
tasks.matching { it.name == "preDebugBuild" || it.name == "preDebugAndroidTestBuild" }.configureEach {
    dependsOn(verifyIsolatedDebugIdentity)
}

// The intermediate identity must never produce a formal release APK.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst { throw GradleException("BK CUT sync candidate release packaging is blocked") }
}

tasks.matching { it.name == "prePerformanceBuild" }.configureEach {
    doFirst {
        check(android.defaultConfig.applicationId == "com.beyondchenlin.bkcut.synctest") {
            "Performance verification must retain the isolated application identity"
        }
        check(!runtimeHostProbe && findProperty("smoke") != "true") {
            "Performance verification must use the ordinary application, without probes or automatic edits"
        }
    }
}

