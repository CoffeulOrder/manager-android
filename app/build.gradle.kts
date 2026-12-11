plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// 지정하지 않으면 debug는 예시 데이터, release는 실제 서버를 쓴다.
val realBackend: String? = providers.gradleProperty("ormo.realBackend").orNull
require(realBackend == null || realBackend == "true" || realBackend == "false") {
    "ormo.realBackend must be true or false."
}

android {
    namespace = "com.ormo.manager"
    // 최신 AndroidX(Compose 1.12 / Lifecycle 2.11)가 compileSdk 37 이상을 요구한다.
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ormo.manager"
        minSdk = 26
        // Android 16(API 36) 이상은 태블릿(>=600dp)에서 screenOrientation 고정을 무시하므로,
        // 가로 고정을 유지하려고 targetSdk는 35로 둔다. (README 참고)
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        buildConfigField("boolean", "USE_REAL_BACKEND", realBackend ?: "false")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "USE_REAL_BACKEND", realBackend ?: "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.okhttp)
    // Gson이 끌어오는 컴파일 검사용 주석 라이브러리는 앱에 필요 없다.
    implementation(libs.gson) { exclude(group = "com.google.errorprone") }

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
