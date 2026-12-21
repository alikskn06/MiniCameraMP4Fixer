plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.albus.minicameramp4fixer"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.albus.minicameramp4fixer"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "1.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // GPL FFmpegKit AAR'ı arm64-v8a + x86_64 içerir (x86_64 = Android Studio emülatörü).
        // Emülatörde çalıştırmayacaksanız APK boyutunu yaklaşık yarıya indirmek için
        // aşağıdaki satırı açın (yalnızca arm64-v8a kalır):
        // ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release {
            optimization {
                enable = false
                //packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    // android/app/libs/ içine bırakılan yerel AAR/JAR dosyaları (ör. GPL FFmpegKit AAR) otomatik alınır.
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    // FFmpegKit AAR'ı com.arthenica.smartexception.java.Exceptions sınıfına referans verir;
    // bu sınıflar AAR'ın içine gömülü DEĞİLDİR (üst POM'daki zorunlu bağımlılık: 0.2.1).
    implementation("com.arthenica:smart-exception-java:0.2.1")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}