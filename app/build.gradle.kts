import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

// Numero da versao, aumentado sozinho pelo PUBLICAR ATUALIZACAO.bat a cada publicacao.
val versao = Properties().apply {
    rootProject.file("versao.properties").inputStream().use { load(it) }
}

// Assinatura propria do aplicativo. O celular so aceita a atualizacao automatica se a versao
// nova tiver a MESMA assinatura da instalada -- por isso a chave fica guardada em assinatura/ e
// nunca deve ser trocada. A senha mora em assinatura/assinatura.properties (nunca copiar para
// documento nenhum).
val assinatura = Properties().apply {
    val f = rootProject.file("assinatura/assinatura.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val enderecoAtualizacao = Properties().apply {
    val f = rootProject.file("assinatura/atualizacao.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}.getProperty("url", "")
val temAssinatura = assinatura.getProperty("arquivo") != null

android {
    namespace = "com.example.heartbeat"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.heartbeat"
        minSdk = 24
        targetSdk = 36
        versionCode = versao.getProperty("codigo").toInt()
        versionName = versao.getProperty("nome")
        // Onde o app procura a versao nova. Vem de um arquivo local (fora do repositorio);
        // sem ele a atualizacao automatica fica desligada.
        buildConfigField("String", "ATUALIZACAO_URL", "\"$enderecoAtualizacao\"")
    }

    signingConfigs {
        if (temAssinatura) {
            create("heartbeat") {
                storeFile = rootProject.file(assinatura.getProperty("arquivo"))
                storePassword = assinatura.getProperty("senha")
                keyAlias = assinatura.getProperty("apelido")
                keyPassword = assinatura.getProperty("senha")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (temAssinatura) signingConfig = signingConfigs.getByName("heartbeat")
        }
        debug {
            // Mesma chave no debug: instalar pelo cabo nunca briga com a versao publicada.
            if (temAssinatura) signingConfig = signingConfigs.getByName("heartbeat")
        }
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = true
      shaders = false
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
      }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)
}
