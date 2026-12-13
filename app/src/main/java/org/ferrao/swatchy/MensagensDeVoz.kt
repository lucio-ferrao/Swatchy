package org.ferrao.swatchy

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * As mensagens de voz do WhatsApp ("🎤 Mensagem de voz (0:12)") passadas a texto, para o relógio mostrar o que se disse
 * em vez disso ([texto]). O áudio é o que o WhatsApp guarda em [PASTA] (a Swatchy precisa do acesso a todos os
 * ficheiros): o .opus que apareceu lá a partir da hora da mensagem, com a duração que ela diz. Descodifica-se aqui e o
 * Whisper do Corsair reconhece-o, pelo Home Assistant ([Voz.transcrever]). O WhatsApp pode descarregá-lo só depois da
 * notificação: procura-se de [INTERVALO_MS] em [INTERVALO_MS] até [ESPERA_MS]. Quando uma transcrição chega, [pronta]
 * é chamado na thread principal.
 */
class MensagensDeVoz(private val defs: Definicoes, private val pronta: () -> Unit) {
    private val principal = Handler(Looper.getMainLooper())

    /** Por hora da mensagem: a transcrição, ou null enquanto não chega ou se falhou; só as mais recentes. */
    private val transcricoes = object : LinkedHashMap<Long, String?>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String?>) = size > MAXIMO
    }

    /** Os ficheiros já dados a uma mensagem, para duas da mesma duração não ficarem com o mesmo. */
    private val usados = HashSet<String>()

    /**
     * A transcrição da mensagem [texto] da app [pacote], enviada à [hora], se for uma mensagem de voz do WhatsApp e já
     * estiver pronta; se ainda não se pediu, pede-a, uma vez só. Null nas outras, e enquanto não chega.
     */
    fun texto(pacote: String, hora: Long, texto: String): String? {
        if (pacote != WHATSAPP) return null
        val m = VOZ.matchEntire(texto.trim()) ?: return null
        if (hora !in transcricoes) {
            transcricoes[hora] = null
            val duracao = m.groupValues[1].takeIf { it.isNotEmpty() }
                ?.let { it.toInt() * 60 + m.groupValues[2].toInt() }
            Thread({ transcrever(hora, duracao) }, "mensagem-de-voz").start()
        }
        return transcricoes[hora]
    }

    private fun transcrever(hora: Long, duracao: Int?) {
        // sem token, o reconhecimento devolvia o aviso como se fosse o que se disse
        if (defs.tokenHa() == null) return registar("mensagem de voz por transcrever: falta o token do Home Assistant")
        val t0 = System.currentTimeMillis()
        val texto = try {
            var f = ficheiro(hora, duracao)
            while (f == null && System.currentTimeMillis() - t0 < ESPERA_MS) {
                Thread.sleep(INTERVALO_MS)
                f = ficheiro(hora, duracao)
            }
            if (f == null) {
                registar("mensagem de voz sem ficheiro ao fim de ${ESPERA_MS / 1000} s")
                return
            }
            Voz.transcrever(defs, pcm(f)).ifBlank { null }
        } catch (e: Exception) {
            Log.w(TAG, "mensagem de voz", e)
            registar("mensagem de voz por transcrever: $e")
            return
        }
        registar("mensagem de voz${duracao?.let { " de $it s" }.orEmpty()} transcrita em " +
            "${(System.currentTimeMillis() - t0) / 1000} s")
        principal.post {
            transcricoes[hora] = texto
            pronta()
        }
    }

    /**
     * O .opus mais antigo das duas semanas mais recentes de [PASTA] que apareceu desde pouco antes da [hora]
     * ([ANTES_MS]), com a [duracao] (s) que a notificação diz, se a disser (±[FOLGA_S]); null se ainda não estiver lá.
     */
    @Synchronized
    private fun ficheiro(hora: Long, duracao: Int?): File? {
        val semanas = File(PASTA).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }.take(2)
        val f = semanas.flatMap { s -> s.listFiles { f -> f.name.endsWith(".opus") }.orEmpty().toList() }
            .filter { it.lastModified() >= hora - ANTES_MS && it.path !in usados }
            .sortedBy { it.lastModified() }
            .firstOrNull { duracao == null || abs(segundos(it) - duracao) <= FOLGA_S }
        if (f != null) usados += f.path
        return f
    }

    /** A duração de [f], em segundos. */
    private fun segundos(f: File): Long {
        val e = MediaExtractor()
        try {
            e.setDataSource(f.path)
            return (0 until e.trackCount).map { e.getTrackFormat(it) }
                .firstOrNull { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION)
                ?.let { (it + 500_000) / 1_000_000 } ?: -1
        } finally {
            e.release()
        }
    }

    /** O áudio de [f] descodificado em PCM de 16 bits, mono, a 16 kHz, como o [Voz.transcrever] o quer. */
    private fun pcm(f: File): ByteArray {
        val e = MediaExtractor()
        try {
            e.setDataSource(f.path)
            val faixa = (0 until e.trackCount)
                .first { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            e.selectTrack(faixa)
            val formato = e.getTrackFormat(faixa)
            var taxa = formato.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var canais = formato.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val codec = MediaCodec.createDecoderByType(formato.getString(MediaFormat.KEY_MIME)!!)
            val saida = ByteArrayOutputStream()
            try {
                codec.configure(formato, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var fimDaEntrada = false
                while (true) {
                    if (!fimDaEntrada) {
                        val i = codec.dequeueInputBuffer(ESPERA_US)
                        if (i >= 0) {
                            val n = e.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                fimDaEntrada = true
                            } else {
                                codec.queueInputBuffer(i, 0, n, e.sampleTime, 0)
                                e.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, ESPERA_US)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        taxa = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        canais = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    } else if (o >= 0) {
                        val b = codec.getOutputBuffer(o)!!
                        val bytes = ByteArray(info.size)
                        b.position(info.offset)
                        b.get(bytes)
                        saida.write(bytes)
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            } finally {
                codec.release()
            }
            return dezasseisKhz(saida.toByteArray(), taxa, canais)
        } finally {
            e.release()
        }
    }

    /**
     * PCM de 16 bits com [canais] intercalados, a [taxa], em mono a 16 kHz: a média dos canais e, para cada amostra
     * nova, a média das amostras que lhe cabem (de 48 kHz, as 3; como em [Voz]).
     */
    private fun dezasseisKhz(pcm: ByteArray, taxa: Int, canais: Int): ByteArray {
        val e = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val n = e.remaining() / canais
        val mono = IntArray(n) { i -> (0 until canais).sumOf { c -> e.get(i * canais + c).toInt() } / canais }
        val m = (n.toLong() * TAXA / taxa).toInt()
        val s = ByteBuffer.allocate(m * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (j in 0 until m) {
            val de = (j.toLong() * taxa / TAXA).toInt()
            val ate = ((j + 1).toLong() * taxa / TAXA).toInt().coerceIn(de + 1, n)
            s.putShort(((de until ate).sumOf { mono[it] } / (ate - de)).toShort())
        }
        return s.array()
    }

    private fun registar(texto: String) {
        principal.post { Nucleo.registar(texto) }
    }

    companion object {
        private const val TAG = "Swatchy.MensagensDeVoz"
        private const val WHATSAPP = "com.whatsapp"
        private val PASTA = Environment.getExternalStorageDirectory().path +
            "/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"
        /**
         * O texto de uma mensagem de voz, com a duração ("🎤 Mensagem de voz (0:12)"): só ela, sem mais nada além de
         * símbolos e espaços (também os invisíveis que o WhatsApp põe às vezes).
         */
        private val VOZ = Regex("""^\W*(?:mensagem de voz|voice message)\W*?(?:\((\d+):(\d{2})\))?\W*$""",
            RegexOption.IGNORE_CASE)
        private const val TAXA = 16_000
        private const val ANTES_MS = 10_000L
        private const val FOLGA_S = 2
        private const val INTERVALO_MS = 5_000L
        private const val ESPERA_MS = 60_000L
        private const val ESPERA_US = 10_000L
        private const val MAXIMO = 50
    }
}
