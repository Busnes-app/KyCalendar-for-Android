import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Product names, operator line, and default theme from ky-ui's generated brand-build files.
// Krotri ships on Play, GitHub, and our own F-Droid repo; Ky ships only in the main F-Droid repo.
// Refresh from ky-ui:
//   `node <ky-ui>/scripts/brand.mjs <ky-ui>/src/brand.json > app/brand-build.json`
//   `node <ky-ui>/scripts/brand.mjs <ky-ui>/src/brand-krotri.json > app/brand-build-krotri.json`
@Suppress("UNCHECKED_CAST")
fun loadBrand(fileName: String): Map<String, Any> = groovy.json.JsonSlurper().parseText(
    providers.fileContents(layout.projectDirectory.file(fileName)).asText.get(),
) as Map<String, Any>

fun safeBrandText(value: String, label: String): String = value.also {
    require(Regex("""[\p{L}\p{N} .,\- ]+""").matches(it)) { "$label needs escaping: $it" }
}

fun escapeNbsp(value: String): String = value.replace(" ", "\\u00A0")

@Suppress("UNCHECKED_CAST")
fun brandNative(brand: Map<String, Any>, product: String, key: String): String = safeBrandText(
    ((brand["products"] as Map<String, Map<String, Any>>).getValue(product).getValue("native") as Map<String, String>)
        .getValue(key),
    "$product.$key",
)

@Suppress("UNCHECKED_CAST")
fun brandString(brand: Map<String, Any>, key: String): String = safeBrandText(
    (brand["strings"] as Map<String, String>).getValue(key),
    "strings.$key",
)

fun brandDefaultThemePair(brand: Map<String, Any>, profile: String): String {
    val raw = brand["defaultTheme"] as? String ?: "system"
    return when {
        raw == "system" -> if (profile == "krotri") "heather-pair" else "busnes-pair"
        Regex("""[a-z0-9\-]+""").matches(raw) -> raw
        else -> error("invalid defaultTheme in brand profile $profile: $raw")
    }
}

val kyBrand = loadBrand("brand-build.json")
val krotriBrand = loadBrand("brand-build-krotri.json")

fun com.android.build.api.dsl.ApplicationProductFlavor.applyBrand(profile: String, brand: Map<String, Any>) {
    val productName = brandNative(brand, "kycalendar", "name")
    val launcherLabel = brandNative(brand, "kycalendar", "launcherLabel")
    val accountName = brandNative(brand, "kyidentity", "name")
    val operatorLine = escapeNbsp(brandString(brand, "operatorLine"))
    val krotri = profile == "krotri"
    buildConfigField("String", "BRAND_PROFILE", "\"$profile\"")
    buildConfigField("String", "BRAND_NAME", "\"$productName\"")
    buildConfigField("String", "ACCOUNT_BRAND_NAME", "\"$accountName\"")
    buildConfigField("String", "OPERATOR_LINE", "\"$operatorLine\"")
    buildConfigField("String", "DEFAULT_THEME_PAIR", "\"${brandDefaultThemePair(brand, profile)}\"")
    // Krotri builds have the hosted origin built in and never show server address entry (design §2).
    buildConfigField("String", "HOSTED_ORIGIN", if (krotri) "\"https://calendar.krotri.app\"" else "\"\"")
    // Krotri's legal pages; Ky builds have only a privacy policy.
    buildConfigField("String", "EULA_URL", if (krotri) "\"https://krotri.com/eula.html\"" else "\"\"")
    buildConfigField("String", "PRIVACY_URL", if (krotri) "\"https://krotri.com/privacy.html\"" else "\"https://busnes.app/privacy.html\"")
    resValue("string", "brand_name", productName)
    // Under the phone icon: launcherLabel (Calendar on Krotri, KyCalendar on Ky).
    resValue("string", "app_name", launcherLabel)
    resValue("string", "account_brand_name", accountName)
}

// Every exported component is reachable by any app on the device. The merged manifest must
// export exactly these; checkExportedComponents<Variant> fails on anything else.
val allowedExportedComponents = setOf(
    "org.kysecurity.calendar.MainActivity", // launcher
    // Verified https App Link for the keyring callback; checks state before touching the seed.
    "org.kysecurity.calendar.KeyringCallbackActivity",
    // Third-party; callers need the platform DUMP permission.
    "androidx.profileinstaller.ProfileInstallReceiver",
    // WorkManager (background sync): reachable only with BIND_JOB_SERVICE and DUMP respectively.
    "androidx.work.impl.background.systemjob.SystemJobService",
    "androidx.work.impl.diagnostics.DiagnosticsReceiver",
)

android {
    namespace = "org.kysecurity.calendar"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "org.kysecurity.calendar"
        minSdk = 31
        targetSdk = 36
        versionCode = 4
        versionName = "0.1.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Wave 3 hosted keyring pins; the staging build type switches them to the staging cell.
        buildConfigField("boolean", "IS_STAGING", "false")
        buildConfigField("String", "HOSTED_ISSUER", "\"https://id.krotri.app\"")
        manifestPlaceholders["keyringCallbackHost"] = "calendar.krotri.app"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true // brand_name, app_name and account_brand_name, per flavour
    }

    // F-Droid rejects the Google-encrypted dependency block in an APK; Play reads it from the bundle.
    dependenciesInfo { includeInApk = false }

    flavorDimensions += listOf("brand", "channel")
    productFlavors {
        create("krotri") {
            dimension = "brand"
            isDefault = true
            applyBrand("krotri", krotriBrand)
            manifestPlaceholders["kyBrand"] = "krotri"
        }
        create("ky") {
            dimension = "brand"
            applyBrand("ky", kyBrand)
            manifestPlaceholders["kyBrand"] = "ky"
        }
        create("play") {
            dimension = "channel"
            isDefault = true
            buildConfigField("boolean", "IS_PLAY_CHANNEL", "true")
            manifestPlaceholders["kyChannel"] = "play"
        }
        create("github") {
            dimension = "channel"
            buildConfigField("boolean", "IS_PLAY_CHANNEL", "false")
            manifestPlaceholders["kyChannel"] = "github"
        }
        create("fdroid") {
            dimension = "channel"
            buildConfigField("boolean", "IS_PLAY_CHANNEL", "false")
            manifestPlaceholders["kyChannel"] = "fdroid"
        }
    }

    signingConfigs {
        create("release") {
            val storePath = System.getenv("KY_RELEASE_STORE_FILE")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("KY_RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("KY_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("KY_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // A debug build pinned to the staging cell, signed only with the staging certificate
        // that calendar.staging.krotri.app's assetlinks.json lists (Wave 3 D5).
        create("staging") {
            initWith(getByName("debug"))
            // Installs next to the released app instead of replacing it.
            applicationIdSuffix = ".github.staging"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "IS_STAGING", "true")
            buildConfigField("String", "HOSTED_ISSUER", "\"https://id.staging.krotri.app\"")
            // Overrides the Krotri flavour's production origin; Ky has no staging variant.
            buildConfigField("String", "HOSTED_ORIGIN", "\"https://calendar.staging.krotri.app\"")
            manifestPlaceholders["keyringCallbackHost"] = "calendar.staging.krotri.app"
        }
        release {
            // Release builds ship arm64-v8a only; debug builds also carry x86_64 for the emulator
            // (design §2): the Go core AAR carries both.
            ndk { abiFilters += "arm64-v8a" }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (!System.getenv("KY_RELEASE_STORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        abortOnError = true
        ignoreTestSources = true
        fatal += listOf(
            "UnknownIssueId",
            "ExportedService",
            "ExportedReceiver",
            "ExportedContentProvider",
            "GrantAllUris",
            "UnsafeIntentLaunch",
            "TrustAllX509TrustManager",
            "InsecureBaseConfiguration",
            "CustomX509TrustManager",
            "BadHostnameVerifier",
            "AllowBackup",
            "WorldReadableFiles",
            "WorldWriteableFiles",
            "HardcodedDebugMode",
            "ContentDescription",
            "HardcodedText",
            "LabelFor",
            "SetTextI18n",
        )
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
        unitTests.all {
            it.useJUnitPlatform()
            // SourceRulesTest reads sources and manifests relative to the module directory.
            it.systemProperty("moduleDir", project.projectDir.absolutePath)
            it.inputs.dir(layout.projectDirectory.dir("src")).withPropertyName("sources")
            it.inputs.file(layout.projectDirectory.file("build.gradle.kts")).withPropertyName("buildScript")
        }
    }
}

// The Calendar Go core (design §3.1), built from source on every build that needs it: never a
// prebuilt AAR. The submodule's gitlink is the one place its KyCalendar commit is recorded.
val goCoreNdkVersion = rootProject.layout.projectDirectory.file("gocore/NDK_VERSION").asFile.readText().trim()
val goCoreSource = rootProject.layout.projectDirectory.dir("gocore/KyCalendar")
val goCoreAar = layout.buildDirectory.file("gocore/calendarcore.aar")
val goCoreNdk = providers.environmentVariable("ANDROID_NDK_HOME")
    .orElse(androidComponents.sdkComponents.sdkDirectory.map { it.dir("ndk/$goCoreNdkVersion").asFile.absolutePath })
val buildGoCore = tasks.register<Exec>("buildGoCore") {
    group = "build"
    description = "Builds the Go core AAR from the pinned KyCalendar source with gomobile."
    val script = rootProject.layout.projectDirectory.file("scripts/build-gocore.sh")
    inputs.file(script).withPropertyName("script")
    inputs.files(fileTree(goCoreSource) { include("go.mod", "go.sum", "**/*.go"); exclude("web/**", "e2e/**") })
        .withPropertyName("goSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("ndk", goCoreNdk)
    // The pinned commit is an input too, so a pin move that changes no Go source still rebuilds
    // the AAR and its commit stamp.
    inputs.property(
        "commit",
        providers.exec { commandLine("git", "-C", goCoreSource.asFile.absolutePath, "rev-parse", "HEAD") }
            .standardOutput.asText.map { it.trim() },
    )
    outputs.file(goCoreAar)
    outputs.file(goCoreAar.map { it.asFile.resolveSibling("calendarcore.aar.commit") })
    val out = goCoreAar.get().asFile.absolutePath
    commandLine("bash", script.asFile.absolutePath, goCoreSource.asFile.absolutePath, goCoreNdk.get(), out)
}

// CI fails when the submodule checkout, its pinned gitlink and the commit the AAR was built from
// disagree, or the checkout has local changes.
tasks.register("checkGoCorePin") {
    group = "verification"
    description = "Fails unless the built Go core AAR matches the pinned KyCalendar commit."
    dependsOn(buildGoCore)
    val root = rootProject.layout.projectDirectory.asFile
    val source = goCoreSource.asFile
    val stamp = goCoreAar.map { it.asFile.resolveSibling("calendarcore.aar.commit") }
    doLast {
        fun git(dir: java.io.File, vararg args: String): String {
            val p = ProcessBuilder(listOf("git", "-C", dir.absolutePath) + args).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText().trim()
            check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $text" }
            return text
        }
        val pinned = git(root, "ls-tree", "HEAD", "gocore/KyCalendar").split(Regex("\\s+")).getOrNull(2)
        val checkedOut = git(source, "rev-parse", "HEAD")
        val dirty = git(source, "status", "--porcelain")
        val built = stamp.get().readText().trim()
        check(pinned != null && pinned == checkedOut && checkedOut == built && dirty.isEmpty()) {
            "Go core pin mismatch: pinned=$pinned checked out=$checkedOut built=$built" +
                if (dirty.isEmpty()) "" else " (the KyCalendar checkout has local changes)"
        }
    }
}

dependencies {
    implementation(files(goCoreAar).builtBy(buildGoCore))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.browser)
    // X-Wing (ML-KEM-768 + X25519) and HKDF for the keyring handoff (Wave 3 §2.3).
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.androidx.room.runtime)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime.ktx)
    ksp(libs.androidx.room.compiler)

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // Compose semantics tests for the calendar views (design §10).
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.junit)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.org.json)
    testImplementation(libs.bouncycastle.bcpkix)
    testRuntimeOnly(libs.junit.vintage)
    testRuntimeOnly(libs.junit.launcher)
    // Lint runs from its own classpath, which the root buildscript floors do not reach.
    constraints {
        libs.bundles.build.tool.floors.get().forEach { add("androidLintTool", it) }
        // Room's annotation processor asks for an older guava (GHSA-xxph-c9ww-hj94). Build-time
        // only: guava is on no runtime classpath and never reaches the APK.
        add("ksp", libs.floor.guava)
    }
}

// Only krotriPlay, krotriGithub, krotriFdroid, and kyFdroid are valid; Ky ships only on F-Droid.
androidComponents.beforeVariants { variantBuilder ->
    val brand = variantBuilder.productFlavors.firstOrNull { it.first == "brand" }?.second
    val channel = variantBuilder.productFlavors.firstOrNull { it.first == "channel" }?.second
    // Staging is a hosted Krotri cell; the self-hosted Ky brand has none.
    if (brand == "ky" && (channel != "fdroid" || variantBuilder.buildType == "staging")) {
        variantBuilder.enable = false
    }
    // JVM unit tests run on the staging build too, so its pinned origin is checked.
    if (variantBuilder.buildType == "staging") {
        (variantBuilder as com.android.build.api.variant.HasHostTestsBuilder)
            .hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}

androidComponents.onVariants { variant ->
    val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val allowed = allowedExportedComponents
    val expectedCallbackHost = if (variant.buildType == "staging") "calendar.staging.krotri.app" else "calendar.krotri.app"
    val variantName = variant.name
    // Every build but staging keeps the released name: another one would be a new app to its users.
    val expectedPackage = "org.kysecurity.calendar" + if (variant.buildType == "staging") ".github.staging" else ""
    val gate = tasks.register("checkExportedComponents${variant.name.replaceFirstChar { it.uppercase() }}") {
        group = "verification"
        description = "Fails if the merged manifest exports a component outside the allowlist."
        inputs.file(mergedManifest).withPropertyName("mergedManifest")
        doLast {
            val ns = "http://schemas.android.com/apk/res/android"
            val root = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(mergedManifest.get().asFile)
                .documentElement
            val packageName = root.getAttribute("package")
            if (packageName != expectedPackage) {
                throw GradleException("$variantName must be built as $expectedPackage, got $packageName.")
            }
            // Two installed apps can't share an authority, so each has to start with this build's own name.
            val providers = root.getElementsByTagName("provider")
            val foreignAuthorities = (0 until providers.length)
                .flatMap { (providers.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "authorities").split(";") }
                .filterNot { it.startsWith("$expectedPackage.") }
            if (foreignAuthorities.isNotEmpty()) {
                throw GradleException("Provider authorities of $variantName must start with $expectedPackage: $foreignAuthorities.")
            }
            val exported = listOf("activity", "activity-alias", "service", "receiver", "provider")
                .flatMap { tag ->
                    val nodes = root.getElementsByTagName(tag)
                    (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
                }
                .filter { it.getAttributeNS(ns, "exported") == "true" }
                .map { it.getAttributeNS(ns, "name") }
                .toSortedSet()
            if (exported != allowed) {
                throw GradleException(
                    "Exported components must be exactly allowedExportedComponents in " +
                        "app/build.gradle.kts. Unexpected: ${exported - allowed}. " +
                        "Listed but not exported: ${allowed - exported}.",
                )
            }
            // The keyring App Link must receive exactly this build's cell, never another.
            val activities = root.getElementsByTagName("activity")
            val callbackHosts = (0 until activities.length)
                .map { activities.item(it) as org.w3c.dom.Element }
                .filter { it.getAttributeNS(ns, "name") == "org.kysecurity.calendar.KeyringCallbackActivity" }
                .flatMap { act ->
                    val dataNodes = act.getElementsByTagName("data")
                    (0 until dataNodes.length)
                        .map { (dataNodes.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "host") }
                        .filter { it.isNotEmpty() }
                }
                .toSortedSet()
            if (callbackHosts != sortedSetOf(expectedCallbackHost)) {
                throw GradleException(
                    "KeyringCallbackActivity App Link hosts for $variantName must be exactly " +
                        "[$expectedCallbackHost], got $callbackHosts.",
                )
            }
        }
    }
    tasks.named("check") { dependsOn(gate) }
}

// The upgrade test builds an older version's database from its schema.
android.sourceSets["androidTest"].assets.directories.add("$projectDir/schemas")

ksp {
    // Schemas are committed so each migration can be reviewed and tested.
    arg("room.schemaLocation", "$projectDir/schemas")
}
