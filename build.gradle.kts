// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.compose.compiler) apply false
  alias(libs.plugins.kotlin.serialization) apply false
}
// A pasta do projeto e espelhada pelo Google Drive, que poe um desktop.ini em cada pasta nova --
// inclusive nas da compilacao, e o empacotador do Android trava ao encontrar um. Por isso o que a
// compilacao gera fica fora do Drive: %LOCALAPPDATA%\HeartBeatBuild\<modulo>.
val pastaDeCompilacao = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir"), "HeartBeatBuild")
allprojects {
    layout.buildDirectory.set(File(pastaDeCompilacao, name))
}
