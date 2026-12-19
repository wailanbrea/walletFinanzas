import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.dagger.hilt)
    alias(libs.plugins.devtools.ksp)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.androidx.room)
}

// Credenciales de Salt Edge (sandbox) desde local.properties — nunca van al repo
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Keystore de release desde local.properties — nunca van al repo.
// Antes el buildType release firmaba con la clave debug: un APK distribuible
// llevaba android:debuggable implícito de una firma de prueba y CN=Android Debug.
val releaseStoreFile = localProps.getProperty("wallet.releaseStoreFile")?.trim()
val releaseStorePassword = localProps.getProperty("wallet.releaseStorePassword")
val releaseKeyAlias = localProps.getProperty("wallet.releaseKeyAlias")?.trim()
val releaseKeyPassword = localProps.getProperty("wallet.releaseKeyPassword")
val hasReleaseKeystore = !releaseStoreFile.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "com.bsolutions.wallet"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.bsolutions.wallet"
        minSdk = 26
        targetSdk = 37
        versionCode = 4
        versionName = "1.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        // Salt Edge exige un client secret: nunca debe incluirse en un APK.
        // La sincronización bancaria permanece desactivada hasta migrarla al backend.
        buildConfigField("String", "SALTEDGE_APP_ID", "\"\"")
        buildConfigField("String", "SALTEDGE_SECRET", "\"\"")
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                // hasReleaseKeystore ya garantizó que no son nulas; el compilador no
                // puede smart-castear a través de la variable Boolean.
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            val apiUrl = localProps.getProperty(
                "wallet.apiBaseUrl",
                "https://apiwallet.bsolutions.dev/api/v1/"
            )
            buildConfigField("String", "WALLET_API_BASE_URL", "\"$apiUrl\"")
        }
        release {
            // Nunca heredar la URL debug/local en una build distribuible.
            val apiUrl = localProps.getProperty(
                "wallet.releaseApiBaseUrl",
                "https://apiwallet.bsolutions.dev/api/v1/"
            )
            buildConfigField("String", "WALLET_API_BASE_URL", "\"$apiUrl\"")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sin keystore de release el APK queda SIN FIRMAR a propósito: antes se
            // heredaba la clave debug y un APK distribuible salía con CN=Android Debug
            // (y la auditoría lo tomó por release final). Un APK sin firmar no se
            // instala: falla ruidosamente en vez de fingir que es distribuible.
            signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release") else null
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    testOptions {
        unitTests {
            // Robolectric necesita los recursos del app para dar un Contexto real a los tests de DAO
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    implementation(platform(libs.kotlinx.serialization.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Compose BOM - usa referencias del catálogo de versiones
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.google.material)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Seguridad: BD cifrada (SQLCipher, artefacto moderno compatible con 16KB pages) + prefs cifradas
    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.sqlite.ktx)
    implementation(libs.androidx.security.crypto)

    // Bloqueo biométrico
    implementation(libs.androidx.biometric)

    // Chrome Custom Tabs (widget de conexión bancaria de Salt Edge)
    implementation(libs.androidx.browser)

    // WorkManager + integración con Hilt (workers inyectables)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Network (Retrofit / OkHttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.okhttp.logging.interceptor)

    // Coil for image loading (coil-svg: los logos oficiales de la SB son SVG)
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)

    // Paging3 para paginación en la UI
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Test
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.room.testing)
    // Room sobre JVM para tests unitarios (JdbcSQLiteOpenHelperFactory)
    testImplementation(libs.sqlite.jdbc)
    // Contexto Android en la JVM para construir la base Room real en tests de DAO
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
