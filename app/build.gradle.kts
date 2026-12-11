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
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources { excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/*.SF", "META-INF/versions/9/OSGI-INF/MANIFEST.MF") }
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
