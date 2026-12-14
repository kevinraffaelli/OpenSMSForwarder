plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing (docs/DECISIONS.md D2). The keystore and its passwords stay outside
// the repo: the owner sets these four properties in ~/.gradle/gradle.properties
// (SETUP.md). With none of them set, the release APK is built unsigned and every
// other task works as before.
val releaseSigningNames = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val releaseSigning: Map<String, String?> =
    releaseSigningNames.associateWith { providers.gradleProperty("smsforwarder.release.$it").orNull }
val missingReleaseSigning = releaseSigning.filterValues { it.isNullOrBlank() }.keys
if (missingReleaseSigning.isNotEmpty() && missingReleaseSigning.size < releaseSigningNames.size) {
    // Names only: a value must never reach the build output.
    throw GradleException(
        "Release signing is half configured. Missing in ~/.gradle/gradle.properties: " +
            missingReleaseSigning.joinToString { "smsforwarder.release.$it" }
    )
}

android {
    namespace = "dev.smsforwarder"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.smsforwarder"
        minSdk = 31
        targetSdk = 34
        versionCode = 3
        versionName = "1.1.0"
    }

    signingConfigs {
        if (missingReleaseSigning.isEmpty()) {
            create("release") {
                storeFile = file(releaseSigning.getValue("storeFile")!!)
                storePassword = releaseSigning.getValue("storePassword")
                keyAlias = releaseSigning.getValue("keyAlias")
                keyPassword = releaseSigning.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // No R8: kotlinx.serialization would need keep rules, and the APK is
            // sideloaded, so its size matters less (docs/DECISIONS.md D2).
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    lint {
        // Specification §1 pins the toolchain and library versions, and the owner
        // confirms any change, so "a newer version is available" isn't a finding.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures { compose = true }
    // The shared crypto test vectors (Specification §12.5) are a declared test
    // input, so a vector-only change re-runs the tests instead of coming
    // FROM-CACHE (org.gradle.caching=true).
    sourceSets {
        getByName("test") { resources.srcDir(rootProject.file("testvectors")) }
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // ListenableFuture.await() for PackageManagerCompat.getUnusedAppRestrictionsStatus.
    implementation(libs.androidx.concurrent.futures.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    // The core icon set only: the two icons it lacks are in ui/AppIcons.kt.
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.splashscreen)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.material)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
