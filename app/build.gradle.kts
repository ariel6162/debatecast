import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.debatecast.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.debatecast.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 7
        versionName = "2.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Target Samsung Galaxy S25 (ARM64-v8a) to keep APK compact and fast
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        buildConfigField("String", "GITHUB_OWNER", "\"ariel6162\"")
        buildConfigField("String", "GITHUB_REPO", "\"debatecast\"")
        buildConfigField(
            "String",
            "UPDATE_MANIFEST_URL",
            "\"https://raw.githubusercontent.com/ariel6162/debatecast-downloads/main/update-manifest.json\""
        )
    }

    signingConfigs {
        create("release") {
            val keystoreFile = rootProject.file("keystore/debatecast-release.jks")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                val props = Properties()
                rootProject.file("keystore/signing.properties").takeIf { it.exists() }?.inputStream()?.use { props.load(it) }
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: props.getProperty("storePassword")
                keyAlias = System.getenv("KEY_ALIAS") ?: props.getProperty("keyAlias", "debatecast")
                keyPassword = System.getenv("KEY_PASSWORD") ?: props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val releaseKeystore = rootProject.file("keystore/debatecast-release.jks")
            // ALLOW_UNSIGNED_RELEASE=true: CI builds unsigned APK, signed locally afterwards
            val allowUnsigned = System.getenv("ALLOW_UNSIGNED_RELEASE").equals("true", ignoreCase = true)
            signingConfig = when {
                releaseKeystore.exists() -> signingConfigs.getByName("release")
                allowUnsigned -> null
                else -> signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // On-device zero-shot voice cloning (sherpa-onnx v2.0.3 with Pocket TTS)
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))

    // On-device LLM inference (Google LiteRT-LM with Gemma 4 E2B / E4B on GPU/CPU)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.0")

    // Jetpack Compose Material 3
    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")

    // Networking, serialization, and archive extraction (.tar.bz2 for Pocket TTS)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.apache.commons:commons-compress:1.27.1")

    // Unit testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

// Surface full test failure details in CI logs (names + stack traces)
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}
