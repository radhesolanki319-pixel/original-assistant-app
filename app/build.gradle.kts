plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.radhe.assistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.radhe.assistant"
        minSdk = 26
        targetSdk = 34
        versionCode = 194
        versionName = "0.194.0"
    }

    signingConfigs {
        // Pakki chaabi pehle din se: har build ki signature ek jaisi,
        // naya APK purane ke upar bina hataye install hoga, data bachega.
        getByName("debug") {
            storeFile = file("assistant-debug.keystore")
            storePassword = "assistantapp"
            keyAlias = "assistant"
            keyPassword = "assistantapp"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            // Wahi pakki chaabi jo debug par thi — signature
            // ek jaisi, purane ke upar install hoga, par
            // build debuggable nahi hoga (adb run-as se
            // data nahi khulega).
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Phase 0 code sirf Android framework + Kotlin stdlib use karta hai,
    // taaki neev halki rahe. Neeche wali dependencies aane wale phases
    // ke liye pehle se ghoshit hain (agent loop, network, DB, cron).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    // Shizuku asal control ki neev (v156): binder haalat,
    // anumati, uid/version. Shizuku na ho toh app aaram se
    // chalega, sirf haalat "not installed" dikhegi.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
