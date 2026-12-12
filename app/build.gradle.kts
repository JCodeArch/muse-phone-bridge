plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jonathas.musebridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jonathas.musebridge"
        minSdk = 26
        targetSdk = 34
        // Rastreabilidade P0-0 (2026-12-11): versionCode = número da
        // build do GitHub Actions (GITHUB_RUN_NUMBER, exposto pelo
        // runner) e versionName derivado "0.1.<run>". A versão aparece
        // na UI ("Sobre o app") e no device-info enviado ao Muse, então
        // dá para saber qual build está no celular sem adivinhar pelo
        // comportamento. Build local (sem CI) usa 1 / "0.1.0-dev" e
        // NUNCA deve ser entregue como release: duas builds locais
        // teriam o mesmo versionCode.
        val ciBuildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = ciBuildNumber ?: 1
        versionName = if (ciBuildNumber != null) "0.1.$ciBuildNumber" else "0.1.0-dev"
    }

    signingConfigs {
        // Release assinado com uma chave estável guardada como segredo
        // no GitHub (KEYSTORE_FILE/KEYSTORE_PASSWORD/KEY_ALIAS/
        // KEY_PASSWORD): assim o APK de cada build tem a mesma
        // assinatura e instala por cima da versão anterior. Sem os
        // segredos (build local), usa o keystore de debug.
        create("release") {
            val ksFile = System.getenv("KEYSTORE_FILE")
            if (ksFile != null) {
                storeFile = file(ksFile)
                storeType = "PKCS12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            } else {
                storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    packaging {
        resources {
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/NOTICE.txt"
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
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.google.api-client:google-api-client-android:2.2.0")
    implementation("com.google.apis:google-api-services-drive:v3-rev20240509-2.0.0")
    implementation("com.google.auth:google-auth-library-oauth2-http:1.23.0")
    implementation("com.google.android.gms:play-services-auth:21.2.0") // Google Sign-In p/ Drive
    implementation("com.squareup.okhttp3:okhttp:4.12.0") // WSS client for the V3 relay
    implementation("com.google.zxing:core:3.5.3") // QR code for pairing
}
