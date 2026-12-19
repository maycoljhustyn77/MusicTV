plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.musictv"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.musictv.tv"
        minSdk = 26
        targetSdk = 34 // Android 14, el de la tele de Maycol
        // El número de ejecución de GitHub: cada compilación sube el número (así se puede instalar encima)
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.13-T1p"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        // NewPipeExtractor usa APIs de Java nuevas que Android viejo no trae (minSdk 26 < 33)
        isCoreLibraryDesugaringEnabled = true
    }
    buildTypes {
        release {
            // APK optimizado (R8) para probar la velocidad real en la tele.
            // Firmado con la llave de DEBUG de Android (la pública de siempre, no es la llave de nadie).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":ui"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.4")
}
