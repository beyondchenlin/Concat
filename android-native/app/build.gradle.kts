import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Every sync candidate must include generated bindings and a real native
// engine. No simulated-engine build is admitted; see ../README.md.
val hasEngineBindings = fileTree("src/main/java/uniffi") { include("**/*.kt") }.files.isNotEmpty()
val runtimeHostProbe = findProperty("runtimeHostProbe") == "true"
val downloadProbe = findProperty("downloadProbe") == "true"
val ttsProbe = findProperty("ttsProbe") == "true"
val syncProbe = findProperty("syncProbe") == "true"
val smoke = findProperty("smoke") == "true"
val automatedCheck = smoke || runtimeHostProbe || downloadProbe || ttsProbe || syncProbe

// Include the original runtime's license companions alongside the product and font licenses.
val legalAssets = layout.buildDirectory.dir("generated/bkcut-legal-assets")
val productLicense = rootProject.file("../LICENSE")
val productNotices = rootProject.file("../THIRD_PARTY_NOTICES.md")
val runtimeDist = rootProject.file("../src/agent-runtime/dist")
val runtimeLicense = runtimeDist.resolve("PI-LICENSE.txt")
val runtimeSource = runtimeDist.resolve("android-assets/licenses/PI-SOURCE.txt")
val runtimeSdkNotice = runtimeDist.resolve("PI-MCP-THIRD-PARTY-NOTICES/modelcontextprotocol-typescript-sdk.txt")
val stageQuickAssets by tasks.registering(Sync::class) {
    from(rootProject.file("../assets/quickcut")) { into("quickcut") }
    into(layout.buildDirectory.dir("generated/quick-assets"))
}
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
if (productIdentity !in setOf("isolated", "production", "android-beta")) {
    throw GradleException("bkcutIdentity must be isolated, production or android-beta")
}
val isolatedIdentity = productIdentity == "isolated"
check(!ttsProbe || (isolatedIdentity && !runtimeHostProbe && !downloadProbe))
check(!syncProbe || (isolatedIdentity && !runtimeHostProbe && !downloadProbe && !ttsProbe))
check(!downloadProbe || (isolatedIdentity && !runtimeHostProbe)) {
    "The material download test requires its own isolated test application"
}
val betaIdentity = productIdentity == "android-beta"
if (!isolatedIdentity && automatedCheck) {
    throw GradleException("Production identity cannot run probes or automatic smoke edits")
}
val productApplicationId = when {
    isolatedIdentity -> "com.beyondchenlin.bkcut.synctest"
    betaIdentity -> "com.beyondchenlin.bkcut.beta"
    else -> "com.beyondchenlin.bkcut"
}
val productDataDirectory = if (isolatedIdentity) "app.concat.editor" else productApplicationId
val betaBuild = if (betaIdentity) {
    findProperty("bkcutBetaBuild")?.toString()?.toIntOrNull()?.takeIf { it in 1..999 }
        ?: throw GradleException("Supply a monotonic bkcutBetaBuild in 1..999")
} else 0

// The ABIs to package: the phones' arm64 unless told otherwise
// (-Pabis=arm64-v8a,x86_64 for an emulator on an x86_64 runner).
val abis: List<String> = (findProperty("abis") as String? ?: "arm64-v8a").split(',').map { it.trim() }
val requireQwenGpu = providers.gradleProperty("requireQwenGpu").orNull == "true"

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
        if (downloadProbe) testInstrumentationRunner = "app.concat.editor.material.DownloadInstrumentation"
        if (ttsProbe) testInstrumentationRunner = "app.concat.editor.models.SpeechInstrumentation"
        if (syncProbe) testInstrumentationRunner = "app.concat.editor.ui.projects.SyncInstrumentation"
        minSdk = 26
        targetSdk = 35
        versionCode = if (betaIdentity) (concatVersionCode - (1 shl 24)) * 1000 + betaBuild else concatVersionCode
        versionName = if (betaIdentity) "$concatVersion-beta.$betaBuild" else concatVersion
        manifestPlaceholders["bkcutLabel"] = if (betaIdentity) "BK CUT Beta" else "BK CUT"
        ndk { abiFilters += abis }
        buildConfigField("boolean", "ENGINE_BINDINGS", hasEngineBindings.toString())
        // Compile-time identity, paired with the separately built native library.
        buildConfigField("boolean", "ISOLATED_SYNC_BUILD", isolatedIdentity.toString())
        buildConfigField("String", "PRODUCT_DATA_DIRECTORY", "\"$productDataDirectory\"")
        // CI's emulator build only (-Psmoke=true): exports a pushed clip on
        // launch, see Smoke.kt. The APK that ships never carries it.
        buildConfigField("boolean", "SMOKE", smoke.toString())
        // Package isolation is independent of the destination of a user export.
        buildConfigField("boolean", "PUBLISH_EXPORTS", (!automatedCheck).toString())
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
        create("beta") {
            initWith(getByName("release"))
            signingConfig = null
            matchingFallbacks += listOf("release")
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

    // An opted-in local debug workspace should not lose its offline model on the
    // next build. Neither local settings nor debug flags affect release candidates.
    val localSpeechDir = if (isolatedIdentity) {
        providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orNull
            ?.let { text -> Properties().apply { text.reader().use { load(it) } }.getProperty("bkcut.offlineSpeechDir") }
            ?.takeIf { it.isNotBlank() }?.let { rootProject.file(it) }
    } else null
    val neuTtsDir = providers.gradleProperty("neuTtsDir")
        .orElse(providers.environmentVariable("BK_CUT_NEUTTS_DIR")).orNull?.let { file(it) } ?: localSpeechDir
    val requireClones = providers.gradleProperty("bkcutRequireCloneSpeech").orNull == "true"
    val fullSpeechDebug = isolatedIdentity && (requireClones || localSpeechDir != null ||
        providers.gradleProperty("bkcutRequireOfflineSpeech").orNull == "true")
    if (neuTtsDir != null) {
        check(neuTtsDir.resolve("assets/neutts/index.json").isFile)
        check(neuTtsDir.resolve("assets/neutts-licenses/LICENSE").isFile)
    }
    if (betaIdentity || fullSpeechDebug) {
        val checkTask = if (betaIdentity) "preBetaBuild" else "preDebugBuild"
        tasks.matching { it.name == checkTask }.configureEach {
            doFirst {
                val dir = checkNotNull(neuTtsDir) { "Offline speech requires -PneuTtsDir or BK_CUT_NEUTTS_DIR (full offline pack)" }
                val assets = dir.resolve("assets")
                val model = assets.resolve("neutts")
                val index = JsonSlurper().parse(model.resolve("index.json")) as Map<*, *>
                val required = listOf("lin", "wei", "jun") + (6100..6144).map { "voice-$it" }
                val expectClones = requireClones || index.keys.any { it.toString().startsWith("references/") } ||
                    model.resolve("references").isDirectory
                for (voice in required) {
                    check(listOf("mtv", "txt").all { "$voice.$it" in index }) { "Missing NeuTTS voice $voice" }
                    check(model.resolve("$voice.txt").readText().isNotBlank()) { "Empty transcript for $voice" }
                    if (expectClones && voice.startsWith("voice-")) {
                        val wav = "references/$voice.wav"
                        check(wav in index && model.resolve(wav).length() > 44) { "Missing Base recording $wav" }
                    }
                    if (voice.startsWith("voice-")) check(assets.resolve("neutts-samples/$voice.ogg").length() > 0)
                }
                check(listOf("neutts-backbone-q8_0.gguf", "neutts-decoder-q8_0.gguf").all { it in index })
                check(listOf("data/zh_g2p.bin", "data/base/acronyms.txt").all { it in index }) {
                    "Missing NeuTTS pronunciation data"
                }
                for ((entry, expected) in index) {
                    val input = model.resolve(entry.toString()).canonicalFile
                    check(input.toPath().startsWith(model.canonicalFile.toPath()) && input.isFile && input.length() > 0)
                    val hash = MessageDigest.getInstance("SHA-256")
                    input.inputStream().use { stream ->
                        val buf = ByteArray(131072)
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            hash.update(buf, 0, n)
                        }
                    }
                    check(hash.digest().joinToString("") { "%02x".format(it) } == expected) { "Damaged NeuTTS file $entry" }
                }
                for (abi in abis) check(dir.resolve("jniLibs/$abi/libbkneu.so").length() > 0) { "Missing NeuTTS for $abi" }
            }
        }
    }
    // A nonempty .so can still predate the JNI methods called by this UI.
    if (isolatedIdentity && providers.gradleProperty("bkcutRequireCloud").orNull == "true") {
        val output = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
        tasks.matching { it.name == "assembleDebug" }.configureEach {
            doLast {
                ZipFile(output.get().asFile).use { apk ->
                    for (abi in abis) {
                        val engine = checkNotNull(apk.getEntry("lib/$abi/libconcat_mobile.so"))
                        val markers = mutableSetOf("Java_app_concat_editor_ConcatNative_cloudSyncChecked", "explicitDirection")
                        apk.getInputStream(engine).bufferedReader(Charsets.ISO_8859_1).use { input ->
                            val buffer = CharArray(65536)
                            var tail = ""
                            while (markers.isNotEmpty()) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                val block = tail + String(buffer, 0, n)
                                markers.removeAll { it in block }
                                tail = block.takeLast(80)
                            }
                        }
                        check(markers.isEmpty()) { "Cloud engine missing required capabilities for $abi: $markers" }
                    }
                }
            }
        }
    }
    if (fullSpeechDebug) {
        val output = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
        tasks.matching { it.name == "assembleDebug" }.configureEach {
            doLast {
                // Check the delivered archive too. Native source-set overrides and
                // asset exclusions can drop files even with a complete stage.
                ZipFile(output.get().asFile).use { apk ->
                    fun requirePacked(path: String) = check((apk.getEntry(path)?.size ?: 0L) > 0L) {
                        "Incomplete offline speech APK: missing $path"
                    }
                    for (abi in abis) requirePacked("lib/$abi/libbkneu.so")
                    requirePacked("assets/neutts-licenses/LICENSE")
                    val indexName = "assets/neutts/index.json"
                    requirePacked(indexName)
                    val index = apk.getInputStream(apk.getEntry(indexName)).use { JsonSlurper().parse(it) as Map<*, *> }
                    for (entry in index.keys) requirePacked("assets/neutts/$entry")
                    for (id in 6100..6144) requirePacked("assets/neutts-samples/voice-$id.ogg")
                }
            }
        }
    }
    sourceSets {
        if (neuTtsDir != null && (isolatedIdentity || betaIdentity)) getByName(if (betaIdentity) "beta" else "debug") {
            assets.srcDir(neuTtsDir.resolve("assets"))
            jniLibs.srcDir(neuTtsDir.resolve("jniLibs"))
        }
        if (ttsProbe) getByName("androidTest").java.srcDir("src/ttsTest/java")
        if (syncProbe) getByName("androidTest").java.srcDir("src/syncTest/java")
        if (downloadProbe) {
            getByName("androidTest").java.srcDir("src/downloadTest/java")
        }
        if (runtimeHostProbe) {
            getByName("debug").java.srcDir("src/runtimeProbe/java")
            getByName("androidTest").java.srcDir("src/runtimeProbeTest/java")
        }
        getByName("main") {
            if (hasEngineBindings) java.srcDir("src/native/java")
            assets.srcDir(layout.buildDirectory.dir("generated/quick-assets"))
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
        jniLibs.keepDebugSymbols += setOf("**/libconcat_mobile.so", "**/libc++_shared.so", "**/libonnxruntime.so", "**/libsherpa-onnx-jni.so", "**/libbkqwen.so", "**/libbkqwenvk.so")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
    // The transitive 1.3.1 installer rejects the ART version on Android 15.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // UniFFI's Kotlin calls the engine through JNA.
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    // Scheme B fallback downloader (yt-dlp + FFmpeg for DASH muxing & resilient extraction).
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    testImplementation("junit:junit:4.13.2")
    if (downloadProbe || ttsProbe || syncProbe) androidTestImplementation("androidx.collection:collection:1.4.4")
    testImplementation("org.json:json:20240303")
}

// The app's words: the same locale files the desktop reads
// (src/crates/concat/locales), turned into Android string resources at
// build time, so both apps speak the same 27 languages from one set of
// translations. A key `area.name` is R.string.area_name; `{0}` is the first
// argument of getString/stringResource. Only the keys the Kotlin asks for
// are written. Android then does the rest: the phone's language picks the
// file, right-to-left languages lay out mirrored, and Android 13+ lists the
// languages in the system's per-app language setting (locales_config.xml).
abstract class ConcatLocales : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val locales: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val kotlin: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    // Android's resource folders take the old codes for Hebrew and
    // Indonesian on every version; the scripts of Chinese name the files
    // so that Hong Kong and Macau find Traditional too.
    private fun qualifier(code: String): String = when (code) {
        "en" -> "values"
        "he" -> "values-iw"
        "id" -> "values-in"
        "zh-Hans" -> "values-b+zh+Hans"
        "zh-TW" -> "values-b+zh+Hant"
        else -> if ('-' in code) "values-b+" + code.replace('-', '+') else "values-$code"
    }

    private fun xml(text: String, formatted: Boolean): String {
        var out = text
            .replace("\\", "\\\\")
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("'", "\\'").replace("\"", "\\\"")
            .replace("\n", "\\n")
        if (formatted) {
            out = out.replace("%", "%%")
            out = Regex("""\{(\d+)\}""").replace(out) { "%${it.groupValues[1].toInt() + 1}\$s" }
        }
        if (out.startsWith("@") || out.startsWith("?")) out = "\\" + out
        return out
    }

    @TaskAction
    fun run() {
        val wanted = sortedSetOf<String>()
        val ref = Regex("""R\.string\.([a-z][A-Za-z0-9]*(?:_[a-z][A-Za-z0-9]*)+)""")
        kotlin.asFileTree.matching { include("**/*.kt") }.forEach { file ->
            ref.findAll(file.readText()).forEach { wanted += it.groupValues[1].replace('_', '.') }
        }
        val slurper = groovy.json.JsonSlurper()
        val dir = locales.get().asFile
        val files = dir.listFiles { f -> f.extension == "json" }!!.sortedBy { it.nameWithoutExtension }
        @Suppress("UNCHECKED_CAST")
        val english = slurper.parse(dir.resolve("en.json")) as Map<String, Any>
        val missing = wanted.filter { english[it] !is String }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "no English for ${missing.joinToString()}: add it to src/crates/concat/locales/en.json " +
                    "and run scripts/locales.py"
            )
        }
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val languages = mutableListOf<Pair<String, String>>()
        for (file in files) {
            val code = file.nameWithoutExtension
            @Suppress("UNCHECKED_CAST")
            val data = slurper.parse(file) as Map<String, Any>
            @Suppress("UNCHECKED_CAST")
            val name = ((data["_"] as? Map<String, Any>)?.get("name") as? String) ?: code
            languages += code to name
            val body = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<!-- Made from src/crates/concat/locales/$code.json by the concatLocales task: edit that file. -->\n<resources>\n")
            for (key in wanted) {
                val value = data[key] as? String ?: continue
                val formatted = Regex("""\{\d+\}""").containsMatchIn(english[key] as String)
                val attr = if (formatted) "" else " formatted=\"false\""
                body.append("    <string name=\"${key.replace('.', '_')}\"$attr>${xml(value, formatted)}</string>\n")
            }
            body.append("</resources>\n")
            out.resolve(qualifier(code)).apply { mkdirs() }.resolve("strings.xml").writeText(body.toString())
        }
        // The languages, as the picker in Settings lists them: each in its
        // own words, English first.
        val ordered = languages.sortedBy { if (it.first == "en") "" else it.first }
        val list = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n    <string-array name=\"concat_language_tags\" translatable=\"false\">\n")
        ordered.forEach { list.append("        <item>${it.first}</item>\n") }
        list.append("    </string-array>\n    <string-array name=\"concat_language_names\" translatable=\"false\">\n")
        ordered.forEach { list.append("        <item>${xml(it.second, false)}</item>\n") }
        list.append("    </string-array>\n</resources>\n")
        out.resolve("values").resolve("languages.xml").writeText(list.toString())
        val config = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<locale-config xmlns:android=\"http://schemas.android.com/apk/res/android\">\n")
        ordered.forEach { config.append("    <locale android:name=\"${it.first}\" />\n") }
        config.append("</locale-config>\n")
        out.resolve("xml").apply { mkdirs() }.resolve("locales_config.xml").writeText(config.toString())
    }
}

val concatLocales = tasks.register<ConcatLocales>("concatLocales") {
    locales.set(rootProject.layout.projectDirectory.dir("../src/crates/concat/locales"))
    kotlin.from(layout.projectDirectory.dir("src/main/java"), layout.projectDirectory.dir("src/native/java"))
    outputDir.set(layout.buildDirectory.dir("generated/concatLocales/res"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(concatLocales, ConcatLocales::outputDir)
    }
}

// All sync test variants require real generated bindings and a native library
// for every selected ABI. A fake engine is never a valid acceptance build.
tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(stageLegalAssets, stageMobileLocaleAssets, stageQuickAssets)
    doFirst {
        if (!hasEngineBindings) {
            throw GradleException("BK CUT requires generated native engine bindings")
        }
        for (abi in abis) {
            // The legacy worker accepts single speakers but rejects every shared role.
            // Require the mix parser's diagnostic as a capability marker and check ELF64 e_machine.
            val machine = when (abi) {
                "arm64-v8a" -> 183
                "x86_64" -> 62
                else -> error("Unsupported speech ABI $abi")
            }
            for (name in listOf("libbkqwen.so", "libbkqwenvk.so")) {
                val qwen = file("src/main/jniLibs/$abi/$name")
                val gpu = name == "libbkqwenvk.so"
                if (gpu && !requireQwenGpu && !qwen.exists()) continue
                val restage = "Restage $name for $abi with android-native/stage-qwen-runtime.py"
                check(qwen.isFile && qwen.length() >= 64) { restage }
                val worker = qwen.readBytes()
                val markers = String(worker, Charsets.ISO_8859_1)
                check(worker.copyOfRange(0, 6).contentEquals(byteArrayOf(127, 69, 76, 70, 2, 1)) &&
                    worker[18] == machine.toByte() && worker[19] == 0.toByte() &&
                    markers.contains("Invalid Qwen speaker mix ratio") && markers.contains("BKCUT_SESSION_V1") &&
                    markers.contains("ggml_vulkan") == gpu) { restage }
            }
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

// This admits only unsigned, immutable candidates. The independent
// scripts/bkcut-release-block.py gate still blocks signing and distribution until
// the reviewed release conditions (including device validation) are satisfied.
val verifyUnsignedCandidate by tasks.registering {
    group = "verification"
    description = "Validate identity, immutable source and native provenance before an unsigned candidate"
    doLast {
        check(findProperty("bkcutUnsignedCandidate") == "true") {
            "Release packaging is blocked; only an explicitly requested unsigned production candidate is admitted"
        }
        check(!isolatedIdentity && android.defaultConfig.applicationId == productApplicationId) {
            "An unsigned candidate requires a matching application identity"
        }
        check(!runtimeHostProbe && findProperty("smoke") != "true" && findProperty("startupTrace") != "true") {
            "Production candidates cannot contain runtime probes, automatic edits or startup tracing"
        }
        check(android.buildTypes.getByName("release").signingConfig == null &&
            android.buildTypes.getByName("beta").signingConfig == null) {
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
            receipt["source_tree"] == sourceTree && receipt["identity"] == productIdentity) {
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
            check(found.map { it.name }.containsAll(listOf("libconcat_mobile.so", "libc++_shared.so", "libonnxruntime.so", "libsherpa-onnx-jni.so", "libbkqwen.so"))) {
                "Production candidate is missing a required native library for $abi"
            }
            found
        }.toSet()
        verifyFiles("libraries", libraries)
        verifyFiles("bindings", fileTree("src/main/java/uniffi") { include("**/*.kt") }.files)
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyUnsignedCandidate)
    doFirst { check(productIdentity == "production") }
}
tasks.matching { it.name == "preBetaBuild" }.configureEach {
    dependsOn(verifyUnsignedCandidate)
    doFirst { check(betaIdentity) }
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

