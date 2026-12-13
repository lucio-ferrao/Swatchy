package org.ferrao.swatchy

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.text.format.DateFormat
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Comandos de voz pela app de voz do relógio (relogio/vozSwatchyApp), e respostas ditadas às notificações. O relógio
 * manda o estado (0 = começou a ouvir, 1 = parou) e, entretanto, o áudio: um fluxo de tramas Opus de 80 bytes (20 ms,
 * mono, banda larga) partido à toa pelos avisos Bluetooth. Ouve até se carregar no botão (não deteta o fim da fala),
 * e a resposta desliga-lhe o microfone; por isso o áudio é descodificado à medida que chega e, quando o relógio para
 * (ou ao fim de [MAX_TRAMAS]), vai todo para o reconhecimento do Home Assistant. Um comando vai para o
 * Speech-to-Phrase, em pt-PT, que só reconhece as frases da casa, e o Assist ensaia-o ([ensaiar]): as automações de
 * voz dizem o que fariam ("Vou ligar a luz da sala"), sem fazer nada. Depois de [responderA] (o "Responder" da app das
 * notificações), as falas são a resposta: vão para o Whisper do Corsair ([DITADO], texto livre, até
 * [MAX_TRAMAS_DITADO]). O relógio mostra o que o comando vai fazer ou o que se ditou, por enviar ([porEnviar]): o
 * comando só vai para o Assist, e a resposta só segue pela notificação, quando se carregar em enviar ([enviar]); uma
 * fala nova põe-no de parte. A resposta acaba quando é enviada ou quando a app de voz fecha ([fechada]), e cada ditado
 * espera pelo seguinte até [ESPERA_RESPOSTA_MS]. O que se diz volta ao relógio por [responder], com o que está por
 * enviar. Cada fala e cada envio vão para o registo da Swatchy por [registar], com o que se ouviu e a resposta; dos
 * ditados só vai o destinatário, porque o registo também vai para o Home Assistant. [estado] e [dados] correm na
 * thread da [Relogio].
 */
class Voz(
    private val contexto: Context,
    private val defs: Definicoes,
    private val registar: (String) -> Unit,
    private val responder: (String, Boolean) -> Unit,
) {
    private var sessao: Sessao? = null

    /** Uma resposta por voz à notificação [chave], para [nome]. O ditado seguinte vale se começar até [ate]. */
    private class Resposta(val chave: String, val nome: String) {
        @Volatile var ate = System.currentTimeMillis() + ESPERA_RESPOSTA_MS
    }

    /** A resposta que se está a ditar, se houver. */
    @Volatile private var aResponder: Resposta? = null

    /** O envio do que está à vista no relógio (o comando ou a resposta), à espera de [enviar]; devolve o que mostra. */
    @Volatile private var porEnviar: (() -> String)? = null

    /** As falas seguintes são uma resposta à notificação [chave], para [nome], em vez de comandos. */
    fun responderA(chave: String, nome: String) {
        aResponder = Resposta(chave, nome)
    }

    /** Enviar, na app de voz: envia o que está por enviar, noutra thread, e o relógio mostra o que voltar. */
    fun enviar() {
        val envio = porEnviar ?: return responder("Nada para enviar", false)
        porEnviar = null
        Thread({
            val r = try {
                envio()
            } catch (e: Exception) {
                Log.w(TAG, "envio", e)
                registar("voz: o envio falhou: $e")
                e.message ?: e.toString()
            }
            Log.i(TAG, "resposta: $r")
            responder(r, false)
        }, "voz-enviar").start()
    }

    /** A app de voz fechou: o que estava por enviar e a resposta a meio ficam sem efeito. */
    fun fechada() {
        porEnviar = null
        aResponder = null
    }

    fun estado(valor: ByteArray) {
        Log.i(TAG, "estado: ${valor.joinToString(" ") { "%02x".format(it) }}")
        when (valor.firstOrNull()?.toInt()) {
            0 -> {
                sessao?.fechar()
                porEnviar = null
                val r = aResponder?.takeIf { it.ate > System.currentTimeMillis() }
                aResponder = r
                r?.ate = System.currentTimeMillis() + ESPERA_RESPOSTA_MS
                sessao = Sessao(r)
            }
            1 -> sessao?.fimDoAudio()
        }
    }

    fun dados(valor: ByteArray) {
        sessao?.audio(valor)
    }

    /** Uma fala, do início da gravação no relógio até ao fim do áudio: um comando ou, com [resposta], parte dela. */
    private inner class Sessao(private val resposta: Resposta?) {
        private val resto = ByteArrayOutputStream()  // bytes de Opus que ainda não fazem uma trama
        private val sobra = ByteArrayOutputStream()  // PCM a 48 kHz que ainda não faz uma amostra a 16 kHz
        private val ouvido = ByteArrayOutputStream() // PCM a 16 kHz para o reconhecimento
        private var codec: MediaCodec? = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(FORMATO_OPUS, null, null, 0)
            start()
        }
        private val info = MediaCodec.BufferInfo()
        private var taxa = 48_000
        private var tempo = 0L
        private var tramas = 0
        private var aOuvir = true

        init {
            // Enquanto se fala, resolve o nome e abre a ligação segura ao HA; o reconhecimento reaproveita-a no fim
            Thread({ aquecer() }, "voz-aquecer").start()
        }

        fun audio(bytes: ByteArray) {
            if (!aOuvir) return
            resto.write(bytes)
            val tudo = resto.toByteArray()
            resto.reset()
            var i = 0
            while (tudo.size - i >= TRAMA) {
                ouvido.write(descodificar(tudo.copyOfRange(i, i + TRAMA)))
                i += TRAMA
                tramas++
            }
            resto.write(tudo, i, tudo.size - i)
            if (tramas >= (if (resposta == null) MAX_TRAMAS else MAX_TRAMAS_DITADO)) fimDoAudio()
        }

        /** O relógio parou de ouvir, ou passou o tempo máximo: reconhece-se tudo o que se ouviu, noutra thread. */
        fun fimDoAudio() {
            if (!aOuvir) return
            aOuvir = false
            ouvido.write(descodificar(null))
            libertarCodec()
            val pcm = ouvido.toByteArray()
            val duracao = tramas * 20
            Thread({
                val r = try {
                    if (resposta == null) comando(pcm, duracao) else ditado(resposta, pcm, duracao)
                } catch (e: Exception) {
                    Log.w(TAG, "comando de voz", e)
                    registar("voz: falhou (${segundos(duracao)} de áudio): $e")
                    e.message ?: e.toString()
                }
                Log.i(TAG, "resposta: $r")
                responder(r, porEnviar != null)
            }, "voz").start()
        }

        fun fechar() {
            aOuvir = false
            libertarCodec()
        }

        private fun libertarCodec() {
            codec?.release()
            codec = null
        }

        /** Mete uma trama no descodificador (null = fim) e devolve o PCM a 16 kHz que já tiver saído. */
        private fun descodificar(trama: ByteArray?): ByteArray {
            val c = codec ?: return ByteArray(0)
            val i = c.dequeueInputBuffer(ESPERA_US)
            if (i < 0) Log.w(TAG, "descodificador cheio: trama perdida")
            else if (trama != null) {
                c.getInputBuffer(i)!!.put(trama)
                c.queueInputBuffer(i, 0, trama.size, tempo, 0)
                tempo += 20_000
            } else c.queueInputBuffer(i, 0, 0, tempo, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val saida = ByteArrayOutputStream()
            var tentativas = 0
            while (true) {
                val o = c.dequeueOutputBuffer(info, if (trama == null) ESPERA_US else 0)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) taxa = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                else if (o >= 0) {
                    val b = c.getOutputBuffer(o)!!
                    val bytes = ByteArray(info.size)
                    b.position(info.offset)
                    b.get(bytes)
                    saida.write(bytes)
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (trama != null || ++tentativas > 20) break
            }
            return reamostrar(saida.toByteArray())
        }

        /**
         * De 48 para 16 kHz: média de cada 3 amostras (o áudio de banda larga não passa dos 8 kHz). Leva também um
         * ganho de [GANHO]: o microfone do relógio chega muito baixo (picos de 70 a 1700 em 32767 com fala).
         */
        private fun reamostrar(pcm: ByteArray): ByteArray {
            val k = taxa / TAXA
            if (k <= 1) return pcm
            sobra.write(pcm)
            val tudo = sobra.toByteArray()
            sobra.reset()
            val e = ByteBuffer.wrap(tudo).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val n = e.remaining() / k
            val s = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(n) {
                var soma = 0
                repeat(k) { soma += e.get() }
                s.putShort((soma / k * GANHO).coerceIn(-32768, 32767).toShort())
            }
            sobra.write(tudo, n * k * 2, tudo.size - n * k * 2)
            return s.array()
        }
    }

    /**
     * Um comando: o Speech-to-Phrase reconhece-o e o Assist ensaia-o ([ensaiar]). Se o ensaio diz que vai fazer alguma
     * coisa ([VAI_FAZER]), isso fica à vista, à espera de [enviar], que o manda ao Assist a sério e mostra o que ele
     * responde; o resto (o portão que já está fechado, as horas) mostra-se e acabou. O que não se percebeu vai também
     * para [naoPercebido].
     */
    private fun comando(pcm: ByteArray, duracao: Int): String {
        val t0 = System.currentTimeMillis()
        val texto = reconhecer(defs, pcm, RECONHECEDOR, LINGUA_STT)
        val t1 = System.currentTimeMillis()
        Log.i(TAG, "ouvido: $texto ($duracao ms de áudio, reconhecido em ${t1 - t0} ms)")
        if (texto.isBlank()) {
            registar("voz: nada reconhecido (${segundos(duracao)} de áudio)")
            naoPercebido(pcm, "", "Não percebi")
            return "Não percebi"
        }
        val (previsto, percebeu) = ensaiar(texto)
        Log.i(TAG, "ensaio em ${System.currentTimeMillis() - t1} ms")
        registar("voz: «$texto» (${segundos(duracao)} de áudio, reconhecido em ${segundos(t1 - t0)}), ensaio: " +
            previsto.replace('\n', ' '))
        if (!percebeu) naoPercebido(pcm, texto, previsto)
        if (percebeu && previsto.startsWith(VAI_FAZER)) porEnviar = {
            val t2 = System.currentTimeMillis()
            ensaio(false)
            val (fala, feito) = perguntarAoHa(texto)
            Log.i(TAG, "Assist em ${System.currentTimeMillis() - t2} ms")
            registar("voz: «$texto» enviado, resposta: ${fala.replace('\n', ' ')}")
            if (!feito) naoPercebido(pcm, texto, fala)
            fala
        }
        return previsto
    }

    /**
     * O ensaio de um comando: com o interruptor de ensaio ([Definicoes.vozEnsaio]) ligado, as automações de voz do
     * Home Assistant só dizem o que fariam ("Vou …"); devolve o que o Assist responde e se o percebeu, como
     * [perguntarAoHa]. Sem o interruptor nas Definições, não há ensaio nem comando.
     */
    private fun ensaiar(texto: String): Pair<String, Boolean> {
        if (defs.vozEnsaio == null) return "Falta o interruptor de ensaio da voz nas Definições" to false
        ensaio(true)
        try {
            return perguntarAoHa(texto)
        } finally {
            ensaio(false)
        }
    }

    /**
     * Liga ou desliga o interruptor de ensaio. Também se desliga antes de mandar um comando a sério, para um ensaio
     * que não se conseguiu desligar não fazer do comando outro ensaio.
     */
    private fun ensaio(ligado: Boolean) {
        val entidade = defs.vozEnsaio ?: return
        val c = ligacao(defs, "/api/services/input_boolean/turn_${if (ligado) "on" else "off"}")
            ?: throw IOException(FALTA_HA)
        try {
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("entity_id", entidade).toString().toByteArray()) }
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Ensaio: HTTP ${c.responseCode}")
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    /**
     * Um pedido que a Alexa não percebeu (o Speech-to-Phrase não reconheceu nada, ou o Assist não o entendeu) fica em
     * [NAO_PERCEBIDOS], na pasta da Swatchy, para se corrigir mais tarde (frases novas no Assist): a hora, o que o
     * Whisper ([DITADO], texto livre) ouviu no mesmo áudio, o que o Speech-to-Phrase reconheceu e a resposta. Noutra
     * thread, para a resposta ao relógio não esperar pelo Whisper.
     */
    private fun naoPercebido(pcm: ByteArray, reconhecido: String, resposta: String) {
        val quando = DateFormat.format("yyyy-MM-dd HH:mm:ss", System.currentTimeMillis())
        Thread({
            val ouvido = try {
                "«${reconhecer(defs, pcm, DITADO, LINGUA_DITADO)}»"
            } catch (e: Exception) {
                "falhou ($e)"
            }
            val linha = "$quando | Whisper: $ouvido | Speech-to-Phrase: " +
                (if (reconhecido.isBlank()) "nada" else "«$reconhecido»") + " | resposta: ${resposta.replace('\n', ' ')}\n"
            try {
                File(contexto.getExternalFilesDir(null), NAO_PERCEBIDOS).appendText(linha)
            } catch (e: Exception) {
                Log.w(TAG, "pedido não percebido por guardar", e)
            }
        }, "voz-nao-percebido").start()
    }

    /**
     * O ditado de uma [resposta]: fica à vista, à espera de [enviar], que o envia pela notificação; sem nada percebido,
     * dita-se outra vez.
     */
    private fun ditado(r: Resposta, pcm: ByteArray, duracao: Int): String {
        val t0 = System.currentTimeMillis()
        val texto = reconhecer(defs, pcm, DITADO, LINGUA_DITADO)
        val t1 = System.currentTimeMillis()
        Log.i(TAG, "ditado: $texto ($duracao ms de áudio, reconhecido em ${t1 - t0} ms)")
        registar("voz: ditado para ${r.nome}" + (if (texto.isBlank()) ", nada reconhecido" else "") +
            " (${segundos(duracao)} de áudio, reconhecido em ${segundos(t1 - t0)})")
        if (texto.isBlank()) return "Não percebi. Volta a ditar"
        porEnviar = {
            aResponder = null
            val enviada = Nucleo.ouvinte?.responder(r.chave, texto) == true
            registar("voz: resposta a ${r.nome} ${if (enviada) "enviada" else "por enviar"}")
            if (enviada) "Enviada" else "Não deu para enviar: a notificação já não está no telemóvel"
        }
        return "Para ${r.nome}: «$texto»"
    }

    /**
     * Manda o texto ao agente de conversa do Home Assistant (o Assist, em português) e devolve a resposta falada e se ele
     * o percebeu.
     */
    private fun perguntarAoHa(texto: String): Pair<String, Boolean> {
        val c = ligacao(defs, "/api/conversation/process") ?: return FALTA_HA to true
        try {
            c.setRequestProperty("Content-Type", "application/json")
            val pedido = JSONObject().put("text", texto).put("language", "pt").put("agent_id", "conversation.home_assistant")
            c.outputStream.use { it.write(pedido.toString().toByteArray()) }
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Home Assistant: HTTP ${c.responseCode}")
            val r = JSONObject(c.inputStream.bufferedReader().readText()).getJSONObject("response")
            val fala = r.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech").orEmpty()
            // Se o Assist não percebeu, mostra também o que se ouviu
            return if (r.optString("response_type") == "error") "«$texto»\n$fala" to false else fala.ifEmpty { "Feito" } to true
        } finally {
            c.disconnect()
        }
    }

    /** Um pedido leve ao HA (GET /api/), para a ligação ficar aberta no conjunto do HttpURLConnection. */
    private fun aquecer() {
        val token = defs.tokenHa() ?: return
        val base = defs.haEndereco ?: return
        val t0 = System.currentTimeMillis()
        try {
            val c = URL("$base/api/").openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.inputStream.use { it.readBytes() }  // lida até ao fim, a ligação volta ao conjunto
            Log.i(TAG, "ligação ao HA aberta em ${System.currentTimeMillis() - t0} ms")
        } catch (e: IOException) {
            Log.w(TAG, "aquecer a ligação ao HA: $e")
        }
    }

    companion object {
        /**
         * O texto do Whisper do Corsair ([DITADO]) para o áudio [pcm] (PCM de 16 bits a 16 kHz), com [LEITURA_LONGA_MS]
         * para a resposta: as mensagens de voz do WhatsApp ([MensagensDeVoz]) podem ter minutos.
         */
        fun transcrever(defs: Definicoes, pcm: ByteArray) =
            reconhecer(defs, pcm, DITADO, LINGUA_DITADO, LEITURA_LONGA_MS)

        /**
         * O áudio (PCM de 16 bits a 16 kHz) vai, como WAV, para o [reconhecedor] do Home Assistant; devolve o texto.
         */
        private fun reconhecer(
            defs: Definicoes, pcm: ByteArray, reconhecedor: String, lingua: String, leitura: Int = LEITURA_MS,
        ): String {
            val c = ligacao(defs, "/api/stt/$reconhecedor", leitura) ?: return FALTA_HA
            try {
                c.setRequestProperty("X-Speech-Content",
                    "format=wav; codec=pcm; sample_rate=$TAXA; bit_rate=16; channel=1; language=$lingua")
                c.setFixedLengthStreamingMode(44 + pcm.size)
                c.outputStream.use {
                    it.write(cabecalhoWav(pcm.size))
                    it.write(pcm)
                }
                if (c.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IOException("Reconhecimento: HTTP ${c.responseCode}")
                }
                val r = JSONObject(c.inputStream.bufferedReader().readText())
                if (r.optString("result") != "success") throw IOException("Reconhecimento: ${r.optString("result")}")
                return r.optString("text").trim()
            } finally {
                c.disconnect()
            }
        }

        /** Pedido POST autenticado ao Home Assistant; null sem token. */
        /** Um POST ao [caminho] do Home Assistant das Definições; null sem o endereço ou o token. */
        private fun ligacao(defs: Definicoes, caminho: String, leitura: Int = LEITURA_MS): HttpURLConnection? {
            val base = defs.haEndereco ?: return null
            val token = defs.tokenHa() ?: return null
            return (URL(base + caminho).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = leitura
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
            }
        }

        private const val TAG = "Swatchy.Voz"
        private const val TRAMA = 80
        private const val TAXA = 16_000
        /** 10 s: se ninguém parar o relógio até lá, reconhece-se o que houver */
        private const val MAX_TRAMAS = 500
        /** 30 s, o mesmo para um ditado */
        private const val MAX_TRAMAS_DITADO = 1500
        private const val GANHO = 16
        private const val ESPERA_US = 10_000L
        private const val FALTA_HA = "Falta o endereço ou o token do Home Assistant"
        /** Espera pela resposta do Home Assistant: a normal e a das mensagens de voz ([transcrever]). */
        private const val LEITURA_MS = 30_000
        private const val LEITURA_LONGA_MS = 180_000
        /** O add-on Speech-to-Phrase do HA, com o modelo de português de Portugal */
        private const val RECONHECEDOR = "stt.speech_to_phrase"
        private const val LINGUA_STT = "pt_PT"
        /** O Whisper large-v3-turbo do Corsair (wyoming-faster-whisper), na integração Wyoming do HA: texto livre */
        private const val DITADO = "stt.faster_whisper"
        private const val LINGUA_DITADO = "pt"
        /** Como começa o ensaio de um comando que vai fazer alguma coisa ("Vou ligar a luz da sala") */
        private const val VAI_FAZER = "Vou "
        /** Os pedidos que a Alexa não percebeu ([naoPercebido]), na pasta da Swatchy */
        private const val NAO_PERCEBIDOS = "voz-nao-percebida.log"
        /** Quanto se espera pelo ditado seguinte de uma resposta: o primeiro, depois de "Responder", ou outra vez */
        private const val ESPERA_RESPOSTA_MS = 2 * 60_000L

        private val FORMATO_OPUS = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, TAXA, 1).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusHead".toByteArray()).put(1.toByte()).put(1.toByte()).putShort(0).putInt(TAXA).putShort(0)
                .put(0.toByte()).array()))
            setByteBuffer("csd-1", nanos(0))           // atraso do codificador
            setByteBuffer("csd-2", nanos(80_000_000))  // pré-rolamento
        }

        /** [ms] em segundos, com uma casa decimal, para o registo ("3,1 s"). */
        private fun segundos(ms: Number) = "%.1f s".format(Locale.forLanguageTag("pt-PT"), ms.toDouble() / 1000)

        private fun nanos(n: Long) = ByteBuffer.wrap(ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(n).array())

        /** Cabeçalho WAV (RIFF) para [bytes] de PCM de 16 bits, mono, a [TAXA]. */
        private fun cabecalhoWav(bytes: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(TAXA); putInt(TAXA * 2)
            putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes)
        }.array()
    }
}
