plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.gms.google-services")
}

android {
    namespace = "info.cafferata.riskonacci"
    compileSdk = 36

    defaultConfig {
        applicationId = "info.cafferata.riskonacci"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.0.5"
    }

    signingConfigs {
        create("release") {
            if (project.hasProperty("RISKONACCI_STORE_FILE")) {
                storeFile = file(project.findProperty("RISKONACCI_STORE_FILE") as String)
                storePassword = project.findProperty("RISKONACCI_STORE_PASSWORD") as String
                keyAlias = project.findProperty("RISKONACCI_KEY_ALIAS") as String
                keyPassword = project.findProperty("RISKONACCI_KEY_PASSWORD") as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (project.hasProperty("RISKONACCI_STORE_FILE")) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // Firebase — the shared multiplayer backend for both "Nearby" and
    // "Online" rooms, and the only one: no separate Nearby Connections
    // implementation, since one Firestore-backed transport already works
    // for local and remote play and interoperates with the iOS app.
    implementation(platform("com.google.firebase:firebase-bom:34.15.0"))
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-auth")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.1")

    // Play Billing — verbruikbare tip-jar-aankopen, zelfde patroon als Duski/Dicom Viewer.
    implementation("com.android.billingclient:billing-ktx:9.1.0")

    // Override the ancient androidx.fragment (1.0.0/1.1.0) pulled in transitively via
    // com.google.android.gms:play-services-base (from Play Billing and Firebase). Gradle
    // resolves to the highest version, so the bundled APK ships fragment 1.9.0 instead of
    // 1.1.0, clearing the Play Console "SDK version is outdated" warning. This app is pure
    // Compose and doesn't use fragments itself, so the bump is behaviour-neutral.
    implementation("androidx.fragment:fragment:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}

// Kotlin-lint als losse taak: `./gradlew :app:ktlint`. Regels staan in .editorconfig.
val ktlint: Configuration by configurations.creating

dependencies {
    ktlint("com.pinterest.ktlint:ktlint-cli:1.8.0")
}

tasks.register<JavaExec>("ktlint") {
    group = "verification"
    description = "Controleert de Kotlin-code met ktlint."
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    args("src/**/*.kt")
}
