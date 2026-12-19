import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

/** 转义成可写入 BuildConfig 的字符串字面量。 */
fun buildConfigString(raw: String): String =
    "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val supabaseUrl: String = providers.gradleProperty("SUPABASE_URL").orElse("").get().trim()
val supabaseAnonKey: String = providers.gradleProperty("SUPABASE_ANON_KEY").orElse("").get().trim()
val supabaseSchema: String =
    providers.gradleProperty("SUPABASE_SCHEMA").orElse("").get().trim().ifEmpty { "public" }
val supabaseTable: String =
    providers.gradleProperty("SUPABASE_TABLE").orElse("").get().trim().ifEmpty { "messages" }

// ---------------------------------------------------------------------------
// Release 签名：由 CI（GitHub Secrets）或本地环境变量注入，仓库内不保存任何密钥。
//   SIGNING_STORE_FILE     keystore 绝对路径（CI 里由 base64 secret 解码得到）
//   SIGNING_STORE_PASSWORD  storePassword
//   SIGNING_KEY_ALIAS       keyAlias
//   SIGNING_KEY_PASSWORD    keyPassword
// 四个变量缺任意一个时，release 变体保持未签名（CI 会改跑 assembleDebug）。
// ---------------------------------------------------------------------------
val signingStorePath: String? = System.getenv("SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }
val signingStorePassword: String? = System.getenv("SIGNING_STORE_PASSWORD")
val signingKeyAlias: String? = System.getenv("SIGNING_KEY_ALIAS")
val signingKeyPassword: String? = System.getenv("SIGNING_KEY_PASSWORD")
val hasReleaseSigning: Boolean = signingStorePath != null &&
    File(signingStorePath).isFile &&
    !signingStorePassword.isNullOrBlank() &&
    !signingKeyAlias.isNullOrBlank() &&
    !signingKeyPassword.isNullOrBlank()

android {
    // namespace 用于生成 R / BuildConfig，必须是合法 Java 包名（native 是关键字）
    namespace = "app.floatphone.shell"
    compileSdk = 34

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(signingStorePath!!)
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    defaultConfig {
        applicationId = "app.floatphone.native"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        buildConfigField("String", "SUPABASE_URL", buildConfigString(supabaseUrl))
        buildConfigField("String", "SUPABASE_ANON_KEY", buildConfigString(supabaseAnonKey))
        buildConfigField("String", "SUPABASE_SCHEMA", buildConfigString(supabaseSchema))
        buildConfigField("String", "SUPABASE_TABLE", buildConfigString(supabaseTable))
        buildConfigField(
            "String",
            "START_URL",
            buildConfigString("https://precious-mousse-bb4cda.netlify.app")
        )
    }

    buildTypes {
        debug {
            // 不加 applicationIdSuffix，保证 debug/release 都是 app.floatphone.native，
            // 避免与原 Float APK 之外的包名产生混淆。
            isMinifyEnabled = false
        }
        release {
            // 保持不混淆，避免 @JavascriptInterface 被裁掉；签名来自环境变量。
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*"
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.5")
    implementation("com.google.android.material:material:1.12.0")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
