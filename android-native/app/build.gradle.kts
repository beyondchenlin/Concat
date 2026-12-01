import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest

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
            // Candidate construction is separate from signing and distribution.
            // Only the explicit production-candidate gate below admits this task.
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = null
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-performance.pro")
            buildConfigField("boolean", "SMOKE", "false")
            buildConfigField("boolean", "STARTUP_TRACE", "false")
        }
        // Performance verification only: same isolated identity/data/signature,
        // optimized non-debuggable bytecode, never a formal product release.
        create("performance") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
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
        jniLibs.keepDebugSymbols += setOf("**/libconcat_mobile.so", "**/libc++_shared.so", "**/libonnxruntime.so", "**/libsherpa-onnx-jni.so")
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
    implementation("net.java.dev.jna:jna:5.19.1@aar")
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
            val localSpeech = file("src/main/jniLibs/$abi/libsherpa-onnx-jni.so")
            if (!localSpeech.isFile || localSpeech.length() == 0L) {
                throw GradleException("Missing verified local speech library for $abi; see sherpa-onnx-v1.12.20.json")
            }
            val speechManifest = JsonSlurper().parse(rootProject.file("sherpa-onnx-v1.12.20.json")) as Map<*, *>
            val speechHashes = speechManifest["jni_sha256"] as Map<*, *>
            val speechDigest = MessageDigest.getInstance("SHA-256")
            localSpeech.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    speechDigest.update(buffer, 0, read)
                }
            }
            val actualSpeechHash = speechDigest.digest().joinToString("") { "%02x".format(it) }
            check(actualSpeechHash == speechHashes[abi]) { "Unverified speech runtime for $abi" }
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

// This admits only an unsigned, immutable production candidate. The independent
// scripts/bkcut-release-block.py gate still blocks signing and distribution until
// the reviewed release conditions (including device validation) are satisfied.
val verifyUnsignedProductionCandidate by tasks.registering {
    group = "verification"
    description = "Validate identity, immutable source and native provenance before an unsigned candidate"
    doLast {
        check(findProperty("bkcutUnsignedCandidate") == "true") {
            "Release packaging is blocked; only an explicitly requested unsigned production candidate is admitted"
        }
        check(!isolatedIdentity && android.defaultConfig.applicationId == "com.beyondchenlin.bkcut") {
            "An unsigned production candidate requires the production application identity"
        }
        check(!runtimeHostProbe && findProperty("smoke") != "true" && findProperty("startupTrace") != "true") {
            "Production candidates cannot contain runtime probes, automatic edits or startup tracing"
        }
        check(android.buildTypes.getByName("release").signingConfig == null) {
            "Production candidates must remain unsigned; signing uses the independent release gate"
        }
        check(project.properties.keys.none { it.startsWith("android.injected.signing.") }) {
            "Production candidates reject injected signing properties; signing uses the independent release gate"
        }
        check(abis.isNotEmpty() && abis.distinct().size == abis.size &&
            abis.all { it in setOf("arm64-v8a", "x86_64") }) {
            "Production candidates require a reviewed 64-bit ABI inventory"
        }
        val candidate = findProperty("bkcutCandidateCommit") as String? ?: ""
        check(candidate.matches(Regex("[0-9a-f]{40}"))) {
            "bkcutCandidateCommit must name the full immutable source commit"
        }
        fun git(vararg arguments: String): String {
            val command = listOf("git", "-C", rootProject.file("..").absolutePath) + arguments
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            check(process.waitFor() == 0) { "Cannot validate the production candidate source" }
            return output
        }
        check(git("rev-parse", "HEAD") == candidate &&
            git("diff", "--name-only", "HEAD", "--").isEmpty() &&
            git("ls-files", "--others", "--exclude-standard").isEmpty()) {
            "The production candidate must be built from the named clean source commit"
        }
        val sourceTree = git("rev-parse", "HEAD^{tree}")
        val receiptPath = findProperty("bkcutNativeReceipt") as String? ?: ""
        check(receiptPath.isNotBlank()) { "A native build provenance receipt is required" }
        val receipt = JsonSlurper().parse(rootProject.file(receiptPath), "UTF-8") as? Map<*, *>
            ?: throw GradleException("Invalid native build provenance receipt")
        check(receipt["schema"] == 1 && receipt["source_commit"] == candidate &&
            receipt["source_tree"] == sourceTree && receipt["identity"] == "production") {
            "Native provenance must bind the same source commit, tree and production identity"
        }
        val features = receipt["concat_mobile_features"] as? List<*>
            ?: throw GradleException("Missing native feature inventory")
        check(features.isEmpty()) { "Production native builds cannot enable instrumentation features" }
        fun verifyFiles(section: String, expected: Set<java.io.File>) {
            check(expected.isNotEmpty()) { "Missing $section for the production candidate" }
            val recorded = receipt[section] as? Map<*, *>
                ?: throw GradleException("Missing $section content hashes in native provenance")
            val observed = expected.associateBy { it.relativeTo(projectDir).invariantSeparatorsPath }
            check(recorded.keys == observed.keys) { "Native provenance has a different $section inventory" }
            for ((path, source) in observed) {
                val hash = MessageDigest.getInstance("SHA-256")
                source.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                    }
                }
                val actual = hash.digest().joinToString("") { "%02x".format(it) }
                check(recorded[path] == actual) { "Native provenance content mismatch: $path" }
            }
        }
        val libraries = abis.flatMap { abi ->
            val directory = file("src/main/jniLibs/$abi")
            val found = directory.listFiles()?.filter { it.isFile && it.extension == "so" }.orEmpty()
            check(found.map { it.name }.containsAll(listOf("libconcat_mobile.so", "libc++_shared.so", "libonnxruntime.so", "libsherpa-onnx-jni.so"))) {
                "Production candidate is missing a required native library for $abi"
            }
            found
        }.toSet()
        verifyFiles("libraries", libraries)
        verifyFiles("bindings", fileTree("src/main/java/uniffi") { include("**/*.kt") }.files)
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyUnsignedProductionCandidate)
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

