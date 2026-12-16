plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.musictv.core"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) }
}

dependencies {
    // La API expone StateFlow, así que la UI también necesita Coroutines: se pasa con `api`.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Reproducción (mismas versiones que LrcMusicMaster, que ya compilan y suenan en el celular de Maycol)
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")

    // YouTube solo audio, sin API key (JitPack, ver settings.gradle.kts)
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.27.1")
}
