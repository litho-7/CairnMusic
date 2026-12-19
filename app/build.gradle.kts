plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.litho.cairn"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.litho.cairn"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        val gitHeadText = providers.fileContents(rootProject.layout.projectDirectory.file(".git/HEAD"))
            .asText
            .orElse("")
            .get()
            .trim()
        val gitCommit = when {
            gitHeadText.startsWith("ref:") -> {
                val refPath = gitHeadText.removePrefix("ref:").trim()
                val directRef = providers.fileContents(rootProject.layout.projectDirectory.file(".git/$refPath"))
                    .asText
                    .orElse("")
                    .get()
                    .trim()
                if (directRef.isNotEmpty()) {
                    directRef.take(12)
                } else {
                    val packedRefs = providers.fileContents(rootProject.layout.projectDirectory.file(".git/packed-refs"))
                        .asText
                        .orElse("")
                        .get()
                    packedRefs.lineSequence()
                        .firstOrNull { !it.startsWith("#") && !it.startsWith("^") && it.endsWith(" $refPath") }
                        ?.substringBefore(' ')
                        ?.trim()
                        ?.take(12)
                        ?: "unknown"
                }
            }
            gitHeadText.isNotEmpty() -> gitHeadText.take(12)
            else -> "unknown"
        }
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

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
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
