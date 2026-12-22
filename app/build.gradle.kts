plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.andrea.r1launcher"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.andrea.r1launcher"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        // what goes on the R1: smaller, and Android can compile it (a debug build always runs uncompiled).
        // Signed with the same local key as the debug build, so one updates the other and keeps all data.
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources { excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/*.SF", "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            "org/bouncycastle/pqc/**", "org/bouncycastle/x509/*.properties", "org/bouncycastle/pkix/*.properties") }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.zxing:core:3.5.3")
    // local certificate authority for the Wi-Fi photo page (https on the LAN)
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    implementation("com.sun.mail:android-activation:1.6.7")
}

// The mini-apps live in ../apps (easy to edit). They are bundled into the APK
// as assets/apps/* so a fresh install already has the samples.
val bundleApps by tasks.registering(Sync::class) {
    from(rootProject.file("apps"))
    into(layout.buildDirectory.dir("bundled/apps"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("bundled"))
tasks.named("preBuild") { dependsOn(bundleApps) }
