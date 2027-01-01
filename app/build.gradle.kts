import groovy.json.JsonSlurper
import java.io.StringReader
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

data class CairnVersionSpec(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: String,
    val prereleaseNumber: Int
) {
    val channel: String = prerelease.ifEmpty { "stable" }

    val baseVersionName: String =
        if (prerelease.isEmpty()) "$major.$minor.$patch"
        else "$major.$minor.$patch-$prerelease.$prereleaseNumber"

    val versionCode: Int = run {
        require(major >= 0) { "version.properties: major must be >= 0 (got $major)" }
        require(minor in 0..99) { "version.properties: minor must be in 0..99 (got $minor)" }
        require(patch in 0..99) { "version.properties: patch must be in 0..99 (got $patch)" }
        val channelOffset = when (prerelease) {
            "" -> 99
            "alpha" -> {
                require(prereleaseNumber in 1..29) {
                    "version.properties: prereleaseNumber for alpha must be in 1..29 (got $prereleaseNumber)"
                }
                prereleaseNumber
            }
            "beta" -> {
                require(prereleaseNumber in 1..30) {
                    "version.properties: prereleaseNumber for beta must be in 1..30 (got $prereleaseNumber)"
                }
                29 + prereleaseNumber
            }
            "rc" -> {
                require(prereleaseNumber in 1..39) {
                    "version.properties: prereleaseNumber for rc must be in 1..39 (got $prereleaseNumber)"
                }
                59 + prereleaseNumber
            }
            else -> error("version.properties: unsupported prerelease '$prerelease' (use '', alpha, beta, or rc)")
        }
        major * 1_000_000 + minor * 10_000 + patch * 100 + channelOffset
    }
}

val versionPropsFile = rootProject.layout.projectDirectory.file("version.properties")
val versionPropsText = providers.fileContents(versionPropsFile).asText.get()
val versionProps = Properties().apply { load(StringReader(versionPropsText)) }
val cairnVersion = CairnVersionSpec(
    major = versionProps.getProperty("major")?.trim()?.toInt()
        ?: error("Missing 'major' in version.properties"),
    minor = versionProps.getProperty("minor")?.trim()?.toInt()
        ?: error("Missing 'minor' in version.properties"),
    patch = versionProps.getProperty("patch")?.trim()?.toInt()
        ?: error("Missing 'patch' in version.properties"),
    prerelease = versionProps.getProperty("prerelease")?.trim()?.lowercase().orEmpty(),
    prereleaseNumber = versionProps.getProperty("prereleaseNumber")?.trim()?.toIntOrNull() ?: 0
)

val localProps = Properties().apply {
    val localPropsFile = rootProject.layout.projectDirectory.file("local.properties").asFile
    if (localPropsFile.exists()) {
        localPropsFile.inputStream().use { load(it) }
    }
}

fun signingProp(envKey: String, propKey: String): String? =
    providers.environmentVariable(envKey).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStoreFile = signingProp("CAIRN_STORE_FILE", "cairn.signing.storeFile")
val releaseStorePassword = signingProp("CAIRN_STORE_PASSWORD", "cairn.signing.storePassword")
val releaseKeyAlias = signingProp("CAIRN_KEY_ALIAS", "cairn.signing.keyAlias")
val releaseKeyPassword = signingProp("CAIRN_KEY_PASSWORD", "cairn.signing.keyPassword")
val hasReleaseSigning = releaseStoreFile != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "com.litho.cairn"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.litho.cairn"
        minSdk = 24
        targetSdk = 37
        versionCode = cairnVersion.versionCode
        versionName = cairnVersion.baseVersionName

        buildConfigField("String", "BASE_VERSION_NAME", "\"${cairnVersion.baseVersionName}\"")
        buildConfigField("String", "VERSION_CHANNEL", "\"${cairnVersion.channel}\"")

        val gitCommit = runCatching {
            val gitExec = providers.exec {
                commandLine("git", "rev-parse", "--short=12", "HEAD")
                isIgnoreExitValue = true
            }
            if (gitExec.result.get().exitValue == 0) {
                gitExec.standardOutput.asText.get().trim().ifEmpty { "unknown" }
            } else {
                "unknown"
            }
        }.getOrDefault("unknown")
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "edition"
    productFlavors {
        create("full") {
            dimension = "edition"
            isDefault = true
            buildConfigField("boolean", "IS_FULL", "true")
        }
        create("store") {
            dimension = "edition"
            applicationIdSuffix = ".store"
            versionNameSuffix = "-store"
            buildConfigField("boolean", "IS_FULL", "false")
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)

    // Online audio source plugins & networking exist ONLY in the `full` flavor.
    "fullImplementation"(libs.okhttp)
    "fullImplementation"(libs.quickjs.kt.android)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

val verifyVersionConfig = tasks.register("verifyVersionConfig") {
    group = "verification"
    description = "Validates version.properties against app/src/main/assets/changelog.json."

    val expectedName = cairnVersion.baseVersionName
    val expectedCode = cairnVersion.versionCode
    val changelogFile = layout.projectDirectory.file("src/main/assets/changelog.json")
    inputs.file(versionPropsFile)
    inputs.file(changelogFile)

    doLast {
        val file = changelogFile.asFile
        if (!file.exists()) {
            error("Missing changelog file: ${file.absolutePath}")
        }
        val parsed = JsonSlurper().parseText(file.readText(Charsets.UTF_8)) as? List<*>
            ?: error("changelog.json root must be a JSON array")
        if (parsed.isEmpty()) {
            error("changelog.json must contain at least one release entry")
        }

        val seenNames = mutableSetOf<String>()
        var previousCode = Int.MAX_VALUE
        parsed.forEachIndexed { index, raw ->
            val obj = raw as? Map<*, *>
                ?: error("changelog.json entry #$index must be a JSON object")
            val name = (obj["versionName"] as? String)?.trim().orEmpty()
            val code = (obj["versionCode"] as? Number)?.toInt() ?: -1
            if (name.isEmpty()) {
                error("changelog.json entry #$index is missing versionName")
            }
            if (code <= 0) {
                error("changelog.json entry '$name' must have a positive versionCode (got $code)")
            }
            if (!seenNames.add(name)) {
                error("Duplicate versionName '$name' in changelog.json")
            }
            if (code >= previousCode) {
                error(
                    "changelog.json must be ordered strictly descending by versionCode " +
                        "(entry '$name' has $code, previous was $previousCode)"
                )
            }
            previousCode = code
        }

        val latest = parsed.first() as Map<*, *>
        val latestName = (latest["versionName"] as String).trim()
        val latestCode = (latest["versionCode"] as Number).toInt()
        if (latestName != expectedName || latestCode != expectedCode) {
            error(
                "Version mismatch between version.properties ($expectedName / $expectedCode) " +
                    "and latest changelog.json entry ($latestName / $latestCode)."
            )
        }
    }
}

tasks.register("printVersionInfo") {
    group = "help"
    description = "Prints resolved version metadata derived from version.properties."
    val baseName = cairnVersion.baseVersionName
    val code = cairnVersion.versionCode
    val channel = cairnVersion.channel
    doLast {
        println("baseVersionName = $baseName")
        println("versionCode     = $code")
        println("versionChannel  = $channel")
        println("full            = $baseName ($code)")
        println("store           = $baseName-store ($code)")
    }
}

tasks.named("preBuild") {
    dependsOn(verifyVersionConfig)
}
