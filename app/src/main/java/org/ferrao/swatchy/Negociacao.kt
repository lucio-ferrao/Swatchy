package org.ferrao.swatchy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Troca uma chave NOVA com o relógio por ECDH (X25519, o do Android), como a app da Fossil depois de um reset. O
 * relógio só aceita a troca depois de um desafio com a chave de fábrica, que só o servidor da Fossil sabe: com a
 * [conta], esse desafio passa-se pelo servidor, como na app da Fossil e no dakhnod/WatchAuthenticator; sem ela, só
 * resulta num relógio que não o peça. O servidor fica com a chave antiga (a app da Fossil enviava-lhe a nova; aqui
 * não).
 *
 * Fluxo, na característica [AUTENTICACAO] (`02 op …` do telemóvel, `03 op estado …` do relógio):
 *   com a conta: número de série ([SERIE]); servidor `generate-pairing-key` → 8 bytes R
 *   telefone → 02 01 00 + R                      relógio → 03 01 00 00 + 16 cifrados com a chave de fábrica
 *   servidor `swap-pairing-keys` (os 16) → 16 S  telefone → 02 02 00 + S      relógio → 03 02 00
 *   telefone → 02 03 + chave_pública(32)         relógio → 03 03 00 + chave_pública(32) ⇒ chave = ECDH[:16]
 *   telefone → 02 01 01 + 8 aleatórios           relógio → 03 01 00 01 + 16 cifrados com a chave nova
 *   telefone → 02 02 01 + 16 (metades trocadas)  relógio → 03 02 00 ⇒ a chave nova está confirmada
 * Estados do relógio: 07 resposta errada, 08 fora de ordem (a troca sem o desafio), 0F sem chave.
 */
@SuppressLint("MissingPermission")
class Negociacao(
    private val contexto: Context,
    private val dispositivo: BluetoothDevice,
    private val conta: ContaFossil?,
    private val aoProgredir: (String) -> Unit,
    private val aoTerminar: (ByteArray?) -> Unit,
) : Gatt.Ouvinte {

    private val thread = HandlerThread("negociacao").apply { start() }
    private val handler = Handler(thread.looper)
    private var gatt: Gatt? = null
    private var par: KeyPair? = null
    private var segredo = ByteArray(16)
    private var acabou = false
    private var serie: String? = null
    /** A resposta que se espera ao `02 02`: a do desafio da chave de fábrica, ou a da confirmação da chave nova. */
    private var aResponderDesafio = false

    fun iniciar() = handler.post {
        try {
            par = KeyPairGenerator.getInstance("XDH").generateKeyPair()
        } catch (e: Throwable) {
            aoProgredir("não foi possível carregar a cripto: ${e.message}")
            terminar(null)
            return@post
        }
        aoProgredir("à procura do relógio")
        gatt = Gatt(contexto, dispositivo, handler, this).also { it.ligar() }
    }

    private fun terminar(chave: ByteArray?) {
        if (acabou) return
        acabou = true
        tempoEsgotado?.let { handler.removeCallbacks(it) }
        gatt?.fechar()
        gatt = null
        thread.quitSafely()
        aoTerminar(chave)
    }

    /**
     * Sem resposta do relógio ou do servidor em [ms], desiste com [porque]. Só se cancela este tempo-limite
     * ([tempoEsgotado]): o [handler] é também o do [Gatt], que lá deixa as suas tarefas (a conclusão de cada escrita).
     */
    private fun esperar(ms: Long, porque: String) {
        tempoEsgotado?.let { handler.removeCallbacks(it) }
        tempoEsgotado = Runnable { if (!acabou) { aoProgredir(porque); terminar(null) } }
            .also { handler.postDelayed(it, ms) }
    }

    private var tempoEsgotado: Runnable? = null

    /** [pedido] ao servidor fora da thread do relógio; o resultado segue em [depois], nela. */
    private fun <T> servidor(pedido: () -> T, depois: (T) -> Unit) {
        esperar(ESPERA_SERVIDOR_MS, "o servidor da Fossil não respondeu")
        thread {
            val r = runCatching(pedido)
            handler.post {
                if (acabou) return@post
                r.onSuccess(depois).onFailure {
                    aoProgredir("o servidor da Fossil recusou: ${it.message}")
                    terminar(null)
                }
            }
        }
    }

    override fun ligado() {
        val g = gatt ?: return
        android.util.Log.i(TAG, "serviços descobertos; tem 0005=${g.tem(AUTENTICACAO)}")
        if (!g.tem(AUTENTICACAO)) { aoProgredir("este dispositivo não é o relógio"); terminar(null); return }
        g.avisar(AUTENTICACAO)
        g.pedirMtu(512)
    }

    override fun mtu(mtu: Int) {
        if (conta == null) return enviarPublica()
        val g = gatt ?: return
        if (!g.tem(SERIE)) { aoProgredir("o relógio não dá o número de série"); terminar(null); return }
        aoProgredir("a ler o número de série do relógio")
        esperar(ESPERA_RELOGIO_MS, "o relógio não deu o número de série")
        g.ler(SERIE)
    }

    override fun lido(uuid: UUID, valor: ByteArray) {
        if (uuid != SERIE || conta == null || acabou) return
        val s = String(valor).trim { it <= ' ' || it == '\u0000' }
        serie = s
        aoProgredir("a pedir ao servidor da Fossil o desafio da chave de fábrica do relógio $s")
        servidor({ conta.aleatorioParaEmparelhar(s) }) { r ->
            aoProgredir("a passar o desafio ao relógio")
            esperar(ESPERA_RELOGIO_MS, "o relógio não respondeu ao desafio")
            gatt?.escrever(AUTENTICACAO, byteArrayOf(0x02, 0x01, 0x00) + r)
        }
    }

    /** A troca de chaves: a chave pública do telemóvel ([par]). */
    private fun enviarPublica() {
        // a codificação X.509 da chave pública acaba nos 32 bytes dela; o relógio quere-os pela ordem dele ([daFossil])
        val publica = daFossil(par!!.public.encoded.let { it.copyOfRange(it.size - 32, it.size) })
        android.util.Log.i(TAG, "pública=${publica.size} bytes; a enviar 0x02 0x03")
        aoProgredir("a trocar a chave nova com o relógio")
        esperar(ESPERA_RELOGIO_MS, "o relógio não aceitou a troca de chave")
        gatt?.escrever(AUTENTICACAO, byteArrayOf(0x02, 0x03) + publica)
    }

    override fun mudou(uuid: UUID, valor: ByteArray) {
        if (uuid != AUTENTICACAO || acabou || valor.size < 3) return
        android.util.Log.i(TAG, "resposta 0005: ${valor.joinToString(" ") { "%02x".format(it) }}")
        tempoEsgotado?.let { handler.removeCallbacks(it) }
        val estado = valor[2].toInt() and 0xFF
        try {
            when (valor[1].toInt()) {
                0x03 -> {
                    if (estado != 0) {
                        aoProgredir("o relógio recusou a troca de chave (estado ${estadoDe(estado)})")
                        terminar(null)
                        return
                    }
                    val publicaRelogio = KeyFactory.getInstance("XDH")
                        .generatePublic(X509EncodedKeySpec(X25519_X509 + daFossil(valor.copyOfRange(3, 35))))
                    val s = daFossil(KeyAgreement.getInstance("XDH").run {
                        init(par!!.private)
                        doPhase(publicaRelogio, true)
                        generateSecret()
                    })
                    System.arraycopy(s, 0, segredo, 0, 16)
                    aoProgredir("a confirmar a chave nova")
                    val aleatorios = ByteArray(8).also { SecureRandom().nextBytes(it) }
                    esperar(ESPERA_RELOGIO_MS, "o relógio não respondeu à confirmação")
                    gatt?.escrever(AUTENTICACAO, byteArrayOf(0x02, 0x01, 0x01) + aleatorios)
                }
                0x01 -> {
                    if (estado != 0) {
                        aoProgredir("o relógio recusou o desafio (estado ${estadoDe(estado)})")
                        terminar(null)
                        return
                    }
                    if (valor[3].toInt() == 0x00) return desafioDeFabrica(valor.copyOfRange(4, 20))
                    val chave = SecretKeySpec(segredo, "AES")
                    val zero = IvParameterSpec(ByteArray(16))
                    val cifra = Cipher.getInstance("AES/CBC/NoPadding")
                    cifra.init(Cipher.DECRYPT_MODE, chave, zero)
                    val claro = cifra.doFinal(valor.copyOfRange(4, 20))
                    val trocado = claro.copyOfRange(8, 16) + claro.copyOfRange(0, 8)
                    cifra.init(Cipher.ENCRYPT_MODE, chave, zero)
                    esperar(ESPERA_RELOGIO_MS, "o relógio não respondeu à confirmação")
                    gatt?.escrever(AUTENTICACAO, byteArrayOf(0x02, 0x02, 0x01) + cifra.doFinal(trocado))
                }
                0x02 -> {
                    if (aResponderDesafio) {
                        aResponderDesafio = false
                        if (estado != 0) {
                            aoProgredir("o relógio não aceitou a resposta do servidor (estado ${estadoDe(estado)})")
                            terminar(null)
                            return
                        }
                        aoProgredir("desafio da chave de fábrica passado")
                        enviarPublica()
                    } else if (estado == 0) {
                        aoProgredir("chave nova confirmada pelo relógio")
                        terminar(segredo)
                    } else {
                        aoProgredir("o relógio recusou a confirmação (estado ${estadoDe(estado)})")
                        terminar(null)
                    }
                }
            }
        } catch (e: Exception) {
            aoProgredir("erro na troca de chave: ${e.message}")
            terminar(null)
        }
    }

    /** O relógio cifrou com a chave de fábrica: o servidor responde, e a resposta segue para o relógio. */
    private fun desafioDeFabrica(cifrados: ByteArray) {
        val c = conta
        val s = serie
        if (c == null || s == null) {
            aoProgredir("o relógio pede o desafio da chave de fábrica, que só o servidor da Fossil sabe: falta a conta")
            terminar(null)
            return
        }
        aoProgredir("a pedir ao servidor da Fossil a resposta ao desafio")
        servidor({ c.responderDesafio(s, cifrados) }) { r ->
            aResponderDesafio = true
            esperar(ESPERA_RELOGIO_MS, "o relógio não respondeu à resposta do servidor")
            gatt?.escrever(AUTENTICACAO, byteArrayOf(0x02, 0x02, 0x00) + r)
        }
    }

    override fun desligado() {
        if (!acabou) { aoProgredir("o relógio desligou-se"); terminar(null) }
    }

    override fun escritaFalhou(uuid: UUID) {
        aoProgredir("falha a escrever no relógio")
        terminar(null)
    }

    companion object {
        private const val TAG = "Swatchy"
        private val AUTENTICACAO: UUID = UUID.fromString("3dda0005-957f-7d4a-34a6-74696673696d")
        /** O número de série (Device Information 0x2A25), que o relógio dá antes de autenticar. */
        private val SERIE: UUID = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
        /**
         * Os 32 bytes de uma chave pública ou do segredo X25519 entre a ordem do Android (o byte menos significativo à
         * frente, como no RFC 7748) e a do relógio e da biblioteca da Fossil, ao contrário: com a do Android, a
         * confirmação da chave nova falhou (estado 07, 13/12/2026).
         */
        private fun daFossil(b: ByteArray) = b.reversedArray()

        /** O cabeçalho X.509 de uma chave pública X25519, a que se juntam os 32 bytes da do relógio. */
        private val X25519_X509 = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00)
        private const val ESPERA_RELOGIO_MS = 15_000L
        private const val ESPERA_SERVIDOR_MS = 30_000L

        private fun estadoDe(e: Int) = when (e) {
            0x07 -> "07, resposta errada"
            0x08 -> "08, fora de ordem"
            0x0F -> "0F, sem chave"
            else -> "%02X".format(e)
        }

        /** Grava a chave (16 bytes) em files/chave, 32 hexadecimais, como a app a lê. */
        fun guardar(contexto: Context, chave: ByteArray) {
            File(contexto.filesDir, "chave").writeText(chave.joinToString("") { "%02x".format(it) })
        }
    }
}
