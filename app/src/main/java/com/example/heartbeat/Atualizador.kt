package com.example.heartbeat

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * O aplicativo se atualiza sozinho, no mesmo padrão do ETFLIX: a versão nova fica publicada no
 * servidor próprio (endereço configurado na compilação), o app confere ao abrir e, com um toque, baixa
 * e instala por cima. Só funciona porque toda versão sai assinada com a mesma chave
 * (pasta assinatura/, ver app/build.gradle.kts). Quem publica é PUBLICAR ATUALIZACAO.bat.
 */
object Atualizador {

    private const val TAG = "Atualizador"

    /** Conferência automática ao abrir o app: no máximo uma a cada tanto. */
    private const val INTERVALO_AUTOMATICO_MS = 10 * 60 * 1000L

    data class Versao(
        val codigo: Int,
        val nome: String,
        val tamanho: Long,
        val sha256: String,
        val novidades: String
    )

    sealed class Estado {
        object Ocioso : Estado()
        object Procurando : Estado()
        object EmDia : Estado()
        data class Disponivel(val versao: Versao) : Estado()
        data class Baixando(val versao: Versao, val porcento: Int) : Estado()
        data class Instalando(val versao: Versao) : Estado()
        data class Erro(val mensagem: String, val versao: Versao? = null) : Estado()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var trabalho: Job? = null
    private var ultimaConferencia = 0L

    private val _estado = MutableStateFlow<Estado>(Estado.Ocioso)
    val estado: StateFlow<Estado> = _estado

    val versaoInstalada: String get() = BuildConfig.VERSION_NAME

    /** [manual] = o usuário tocou em "Procurar atualização"; sem ele, respeita o intervalo. */
    fun procurar(manual: Boolean) {
        if (BuildConfig.ATUALIZACAO_URL.isEmpty()) return
        if (trabalho?.isActive == true) return
        val atual = _estado.value
        if (atual is Estado.Baixando || atual is Estado.Instalando) return
        val agora = SystemClock.elapsedRealtime()
        if (!manual && ultimaConferencia != 0L && agora - ultimaConferencia < INTERVALO_AUTOMATICO_MS) return
        ultimaConferencia = agora

        trabalho = scope.launch {
            if (manual) _estado.value = Estado.Procurando
            try {
                val publicada = withContext(Dispatchers.IO) { lerVersaoPublicada() }
                _estado.value = if (publicada.codigo > BuildConfig.VERSION_CODE) {
                    Estado.Disponivel(publicada)
                } else {
                    Estado.EmDia
                }
            } catch (e: Exception) {
                Log.w(TAG, "Conferência falhou", e)
                // Sem internet ao abrir o app não é motivo de aviso; só quando o usuário pediu.
                _estado.value = if (manual) {
                    Estado.Erro("Não consegui falar com o servidor. Confira a internet e tente de novo.")
                } else {
                    Estado.Ocioso
                }
            }
        }
    }

    /** Baixa e instala [versao]. Pede antes a permissão de instalar, se faltar. */
    fun instalar(context: Context, versao: Versao) {
        if (trabalho?.isActive == true) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            abrirPermissao(context)
            _estado.value = Estado.Erro(
                "Ligue a chave do HeartBeat na tela que abriu, volte e toque em Atualizar de novo.",
                versao
            )
            return
        }
        trabalho = scope.launch {
            try {
                _estado.value = Estado.Baixando(versao, 0)
                val arquivo = withContext(Dispatchers.IO) {
                    baixar(context, versao) { pct -> _estado.value = Estado.Baixando(versao, pct) }
                }
                _estado.value = Estado.Instalando(versao)
                withContext(Dispatchers.IO) { entregarAoInstalador(context, arquivo) }
            } catch (e: Exception) {
                Log.e(TAG, "Atualização falhou", e)
                _estado.value = Estado.Erro(e.message ?: e.javaClass.simpleName, versao)
            }
        }
    }

    /** O aparelho recusou ou o usuário cancelou: volta a oferecer a mesma versão. */
    internal fun instalacaoNaoConcluida(mensagem: String) {
        val versao = (_estado.value as? Estado.Instalando)?.versao
        _estado.value = Estado.Erro(mensagem, versao)
    }

    private fun lerVersaoPublicada(): Versao {
        val endereco = "${BuildConfig.ATUALIZACAO_URL}/versao.json?t=${System.currentTimeMillis()}"
        val conexao = URL(endereco).openConnection() as HttpURLConnection
        try {
            conexao.connectTimeout = 15_000
            conexao.readTimeout = 15_000
            conexao.useCaches = false
            if (conexao.responseCode != 200) {
                throw IllegalStateException("O servidor respondeu ${conexao.responseCode}.")
            }
            val texto = conexao.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(texto)
            return Versao(
                codigo = json.getInt("versao"),
                nome = json.optString("nome", json.getInt("versao").toString()),
                tamanho = json.optLong("tamanho", 0L),
                sha256 = json.optString("sha256", ""),
                novidades = json.optString("novidades", "")
            )
        } finally {
            conexao.disconnect()
        }
    }

    private fun abrirPermissao(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + context.packageName)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                context,
                "Abra Configurações > Apps > Acesso especial > Instalar apps desconhecidos e libere o HeartBeat.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun baixar(context: Context, versao: Versao, progresso: (Int) -> Unit): File {
        val destino = File(context.cacheDir, "atualizacao.apk")
        destino.delete()
        val endereco = "${BuildConfig.ATUALIZACAO_URL}/HeartBeat.apk?v=${versao.codigo}"
        val conexao = URL(endereco).openConnection() as HttpURLConnection
        try {
            conexao.connectTimeout = 20_000
            conexao.readTimeout = 60_000
            conexao.useCaches = false
            if (conexao.responseCode != 200) {
                throw IllegalStateException("O servidor respondeu ${conexao.responseCode} ao baixar o aplicativo.")
            }
            val total = conexao.contentLengthLong.takeIf { it > 0 } ?: versao.tamanho
            val resumo = MessageDigest.getInstance("SHA-256")
            var lidos = 0L
            var ultimoPct = -1
            conexao.inputStream.use { entrada ->
                destino.outputStream().use { saida ->
                    val bloco = ByteArray(64 * 1024)
                    while (true) {
                        val n = entrada.read(bloco)
                        if (n < 0) break
                        saida.write(bloco, 0, n)
                        resumo.update(bloco, 0, n)
                        lidos += n
                        if (total > 0) {
                            val pct = (lidos * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != ultimoPct) {
                                ultimoPct = pct
                                progresso(pct)
                            }
                        }
                    }
                }
            }
            if (versao.tamanho > 0 && lidos != versao.tamanho) {
                throw IllegalStateException("O download veio incompleto ($lidos de ${versao.tamanho} bytes). Tente de novo.")
            }
            val calculado = resumo.digest().joinToString("") { "%02x".format(it) }
            if (versao.sha256.isNotBlank() && !calculado.equals(versao.sha256, ignoreCase = true)) {
                throw IllegalStateException("O arquivo baixado não confere com o publicado. Tente de novo.")
            }
            return destino
        } finally {
            conexao.disconnect()
        }
    }

    private fun entregarAoInstalador(context: Context, arquivo: File) {
        val instalador = context.packageManager.packageInstaller
        val parametros = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        parametros.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Da segunda atualização em diante (o app já é o instalador de si mesmo) dispensa
            // a tela de confirmação; na primeira, o Android pede o toque de qualquer jeito.
            parametros.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessaoId = instalador.createSession(parametros)
        instalador.openSession(sessaoId).use { sessao ->
            sessao.openWrite("heartbeat.apk", 0, arquivo.length()).use { saida ->
                arquivo.inputStream().use { it.copyTo(saida) }
                sessao.fsync(saida)
            }
            val aviso = Intent(context, InstalacaoReceiver::class.java).setPackage(context.packageName)
            var bandeiras = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) bandeiras = bandeiras or PendingIntent.FLAG_MUTABLE
            val pendente = PendingIntent.getBroadcast(context, sessaoId, aviso, bandeiras)
            sessao.commit(pendente.intentSender)
        }
    }
}

/** Recebe do Android o andamento da instalação da versão nova. */
class InstalacaoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val estado = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmar: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmar != null) {
                    confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmar) }
                        .onFailure { Atualizador.instalacaoNaoConcluida("O Android não abriu a tela de confirmação. Tente de novo.") }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED ->
                Atualizador.instalacaoNaoConcluida("Instalação cancelada. Toque em Atualizar quando quiser.")
            else -> {
                val mensagem = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "código $estado"
                Atualizador.instalacaoNaoConcluida("O aparelho não instalou a atualização: $mensagem")
                Toast.makeText(context, "O aparelho não instalou a atualização: $mensagem", Toast.LENGTH_LONG).show()
            }
        }
    }
}

/**
 * Logo depois de o app se atualizar: avisa na barra de notificações e, se havia cinta conectada,
 * já a reconecta (construir o [HeartMonitor] restaura tudo o que estava salvo).
 */
class AtualizadoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        runCatching { HeartMonitor.get(context) }
        Avisos.appAtualizado(context)
    }
}
