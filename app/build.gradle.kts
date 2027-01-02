import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Única fuente de la versión. Se puede forzar con -PappVersion=0.0.1 para probar el actualizador.
val appVersion = providers.gradleProperty("appVersion").getOrElse("0.8.0")

// La clave de firma vive fuera del repo; sin ella, el APK de release sale sin firmar.
val keystore = File(System.getProperty("user.home"), ".config/office-viewer/keystore.properties")
    .takeIf { it.exists() }
    ?.let { file -> Properties().apply { file.inputStream().use(::load) } }

android {
    namespace = "dev.aquino.officeviewer"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "dev.aquino.officeviewer"
        minSdk = 28 // mínimo que exige androidx.pdf
        targetSdk = 36
        versionName = appVersion
        versionCode = appVersion.split(".").map(String::toInt)
            .let { (major, minor, patch) -> major * 10_000 + minor * 100 + patch }
    }
    signingConfigs {
        keystore?.let {
            create("release") {
                storeFile = file(it.getProperty("storeFile"))
                storePassword = it.getProperty("password")
                keyAlias = it.getProperty("keyAlias")
                keyPassword = it.getProperty("password")
            }
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" } // convive con la versión instalada desde releases
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    packaging {
        // Arrastrado por PdfBox: tablas de cifrado poscuántico que ocupan más que toda la app.
        resources.excludes += "org/bouncycastle/pqc/**"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true // PdfBox escribe en el log de Android
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.pdf.compose)
    implementation(libs.pdf.document.service)
    implementation(libs.pdfbox) // solo para escribir las anotaciones
    // Solo para leer los formatos antiguos (.doc y .xls).
    implementation(libs.poi)
    implementation(libs.poi.scratchpad)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.json) // org.json real: el de android.jar es un stub
}
