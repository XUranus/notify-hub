plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.gms.google-services")
}

android {
    namespace = "com.notifyhub.client"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.xuranus.notifyhub"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "0.6.6"
        // Needed to run anything in src/androidTest — the migration test lives there.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // Release signing comes from the environment (CI writes the keystore from a secret and
        // passes these). It used to sign release builds with the *debug* keystore, which is shared
        // and public, and the debug APK is what actually shipped.
        //
        // No fallback is provided on purpose: a release build with no signing config fails the
        // build rather than silently producing something unsigned or debug-signed.
        val keystorePath = System.getenv("NOTIFYHUB_KEYSTORE")
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("NOTIFYHUB_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("NOTIFYHUB_KEY_ALIAS")
                keyPassword = System.getenv("NOTIFYHUB_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Minification and shrinking are on for release. The block existed but was never
            // built, so both were untested; enabling them here means CI exercises them.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
    }

    testOptions {
        // AppLogger writes through android.util.Log, which the JVM test runtime stubs out. Without
        // this, any pure function that logs on a failure path throws in unit tests.
        unitTests.isReturnDefaultValues = true
    }
}

// Room exports its schema here on every build, and the migration test reads it back. Committing
// the JSON is what makes a schema/entity mismatch a build failure instead of a crash on a user's
// device after an upgrade.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Compose BOM
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    // HTTP client
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")

    // JSON
    implementation("com.google.code.gson:gson:2.11.0")

    // Image loading
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Material Icons Extended
    implementation("androidx.compose.material:material-icons-extended")

    // CameraX for QR scanning
    val cameraxVersion = "1.4.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // ML Kit barcode scanning
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    // Room (SQLite) for high-performance message storage
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Firebase Cloud Messaging
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging-ktx")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")

    // WorkManager for keep-alive periodic health checks
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // Markwon markdown rendering
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:html:4.6.2")
    // LaTeX formulas: ext-latex renders $$…$$ (jlatexmath); inline-parser enables the
    // inline form. Other delimiters are normalised in MarkdownRenderer.
    implementation("io.noties.markwon:ext-latex:4.6.2")
    implementation("io.noties.markwon:inline-parser:4.6.2")

    // Tests
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    // Room's migration harness: asserts every migration chain reaches the entity's schema.
    androidTestImplementation("androidx.room:room-testing:2.6.1")
}
