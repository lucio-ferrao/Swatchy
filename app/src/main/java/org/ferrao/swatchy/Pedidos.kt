package org.ferrao.swatchy

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// Protocolo dos Fossil híbridos com ecrã (Hybrid HR, Gen 6 Hybrid), transcrito do Gadgetbridge
// (service/devices/qhybrid, AGPL-3.0). Inteiros em little endian salvo indicação.

val UUID_BASICO: UUID = UUID.fromString("3dda0002-957f-7d4a-34a6-74696673696d")
val UUID_FICHEIROS: UUID = UUID.fromString("3dda0003-957f-7d4a-34a6-74696673696d")
val UUID_DADOS: UUID = UUID.fromString("3dda0004-957f-7d4a-34a6-74696673696d")
val UUID_AUTENTICACAO: UUID = UUID.fromString("3dda0005-957f-7d4a-34a6-74696673696d")
val UUID_EVENTOS: UUID = UUID.fromString("3dda0006-957f-7d4a-34a6-74696673696d")

fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
fun ByteArray.le(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

fun crc32(dados: ByteArray): Int = CRC32().apply { update(dados) }.value.toInt()

/** CRC-32C (Castagnoli), o que o relógio usa no fim de cada ficheiro. */
fun crc32c(dados: ByteArray): Int {
    var crc = 0xFFFFFFFF.toInt()
    for (b in dados) {
        crc = crc xor (b.toInt() and 0xFF)
        repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x82F63B78.toInt() else crc ushr 1 }
    }
    return crc.inv()
}

/** Ficheiro com o cabeçalho de 12 bytes e o CRC-32C no fim, como o relógio os guarda. */
fun comCabecalho(handle: Short, versao: Short, conteudo: ByteArray): ByteArray =
    le(conteudo.size + 16)
        .putShort(handle).putShort(versao).putInt(0).putInt(conteudo.size)
        .put(conteudo).putInt(crc32c(conteudo))
        .array()

object Handles {
    const val ACTIVITY: Short = 0x0100
    const val MUSIC_INFO: Short = 0x0400
    const val NOTIFICATION_IMAGES: Short = 0x0701
    const val CONFIGURATION: Short = 0x0800
    const val NOTIFICATION_PLAY: Short = 0x0900
    const val ALARMS: Short = 0x0A00
    const val DEVICE_INFO: Short = 0x0B00
    const val NOTIFICATION_FILTER: Short = 0x0C00
    const val APP_CODE: Short = 0x15FE
}

/** Um pedido ao relógio. Fica "em curso" e recebe as respostas até [terminado]. */
abstract class Pedido(val uuid: UUID = UUID_FICHEIROS) {
    abstract fun dados(r: Relogio): ByteArray
    open fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {}
    open val terminado: Boolean get() = false
    /** Chamado quando a resposta foi inválida ou o pedido expirou. */
    open fun falhou() {}
    override fun toString(): String = this::class.simpleName ?: "Pedido"
}

/** Escrita sem resposta esperada (os "Request" simples do Gadgetbridge). */
class Escrita(uuid: UUID, private val valor: ByteArray) : Pedido(uuid) {
    override fun dados(r: Relogio) = valor
    override val terminado get() = true
}

/** Pede um MTU maior; termina quando o Android responde. */
class PedidoMtu : Pedido() {
    var feito = false
    override fun dados(r: Relogio) = ByteArray(0)
    override val terminado get() = feito
}

/** Passo interno da fila: corre código quando chega a sua vez. */
class Passo(val accao: () -> Unit) : Pedido() {
    override fun dados(r: Relogio) = ByteArray(0)
    override val terminado get() = true
}

private fun estadoOk(estado: Byte) = estado.toInt() == 0

private fun ivFicheiro(r: Relogio): ByteArray {
    val iv = ByteArray(16)
    System.arraycopy(r.numeroTelefone, 0, iv, 2, 6)
    System.arraycopy(r.numeroRelogio, 0, iv, 9, 7)
    iv[7]++
    return iv
}

/**
 * Envio de um ficheiro já completo (com cabeçalho, se o tiver). Cifrado, usa AES-CTR com a chave
 * do relógio e os números trocados na autenticação, exatamente como o Gadgetbridge.
 */
open class EnviarFicheiro(
    private val handle: Short,
    private val ficheiro: ByteArray,
    private val cifrado: Boolean = false,
    private val aoTerminar: (Boolean) -> Unit = {},
) : Pedido() {
    private var feito = false
    private var avisado = false
    private var crcTotal = 0

    override fun toString() = "EnviarFicheiro(%04x, %d bytes)".format(handle.toInt() and 0xFFFF, ficheiro.size)

    override fun dados(r: Relogio): ByteArray =
        le(15).put(0x03).putShort(handle).putInt(0).putInt(ficheiro.size).putInt(ficheiro.size).array()

    override val terminado get() = feito

    private fun fim(ok: Boolean) {
        if (!avisado) { avisado = true; aoTerminar(ok) }
    }

    override fun falhou() = fim(false)

    override fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {
        if (uuid != UUID_FICHEIROS) return
        when (valor[0].toInt() and 0x0F) {
            3 -> {
                require(valor.size == 5) { "cabeçalho de resposta errado" }
                crcTotal = crc32(ficheiro)
                val maximo = minOf(512, maxOf(23, r.mtu) - 3) - 1
                val pacotes = ficheiro.toList().chunked(maximo).mapIndexed { i, parte ->
                    byteArrayOf(i.toByte()) + parte.toByteArray()
                }
                if (cifrado) {
                    val cifra = Cipher.getInstance("AES/CTR/NoPadding")
                    cifra.init(Cipher.ENCRYPT_MODE, SecretKeySpec(r.chave, "AES"), IvParameterSpec(ivFicheiro(r)))
                    for (p in pacotes) r.gatt?.escrever(UUID_DADOS, cifra.doFinal(p))
                } else {
                    for (p in pacotes) r.gatt?.escrever(UUID_DADOS, p)
                }
            }
            8 -> {
                if (valor.size == 4) return
                val b = valor.le()
                require(estadoOk(valor[3])) { "envio recusado: ${valor[3]}" }
                require(b.getShort(1) == handle) { "handle errado" }
                require(b.getInt(8) == crcTotal) { "CRC errado" }
                r.gatt?.escrever(UUID_FICHEIROS, le(3).put(0x04).putShort(handle).array())
            }
            4 -> {
                if (valor.size == 9) return
                require(valor.size == 4) { "fecho errado" }
                require(valor.le().getShort(1) == handle) { "handle de fecho errado" }
                require(estadoOk(valor[3])) { "fecho recusado: ${valor[3]}" }
                feito = true
                fim(true)
            }
            9 -> error("tempo esgotado no envio")
        }
    }
}

/** Procura o handle atual de um tipo de ficheiro (o relógio numera-os, por exemplo a atividade). */
class ProcurarFicheiro(private val major: Byte, private val aoProcurar: (Short?) -> Unit) : Pedido() {
    private var feito = false
    private var buffer: ByteBuffer? = null
    private var conteudo: ByteArray? = null

    override fun dados(r: Relogio) = byteArrayOf(0x02, 0xFF.toByte(), major)
    override val terminado get() = feito

    override fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {
        if (uuid == UUID_FICHEIROS) {
            when (valor[0].toInt() and 0x0F) {
                2 -> {
                    require(estadoOk(valor[3])) { "procura recusada: ${valor[3]}" }
                    val tamanho = valor.le().getInt(4)
                    if (tamanho == 0) { feito = true; aoProcurar(null); return }
                    buffer = ByteBuffer.allocate(tamanho)
                }
                8 -> {
                    feito = true
                    val dados = requireNotNull(conteudo) { "procura sem dados" }
                    require(crc32(dados) == valor.le().getInt(8)) { "CRC errado na procura" }
                    aoProcurar(dados.le().getShort(0))
                }
            }
        } else if (uuid == UUID_DADOS) {
            buffer?.put(valor, 1, valor.size - 1)
            if (valor[0].toInt() and 0x80 != 0) conteudo = buffer?.array()
        }
    }
}

/** Lê um ficheiro inteiro (com cabeçalho e CRC). Cifrado, decifra pacote a pacote. */
class LerFicheiro(
    handle: Short,
    private val cifrado: Boolean = false,
    private val aoLer: (ByteArray) -> Unit,
) : Pedido() {
    private val major = (handle.toInt() shr 8).toByte()
    private val minor = handle.toByte()
    private var feito = false
    private var tamanho = 0
    private var buffer: ByteBuffer? = null
    private var conteudo: ByteArray? = null
    private var ivOriginal = ByteArray(16)
    private var pacotes = 0
    private var incremento = 0x1f
    private var chave: SecretKeySpec? = null

    override fun dados(r: Relogio): ByteArray =
        le(11).put(0x01).put(minor).put(major).putInt(0).putInt(-1).array()

    override val terminado get() = feito

    private fun somarIv(iv: ByteArray, quanto: Int): ByteArray {
        val novo = iv.copyOf()
        val b = ByteBuffer.wrap(novo) // big endian, como no Gadgetbridge
        b.putInt(12, b.getInt(12) + quanto)
        return novo
    }

    override fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {
        if (uuid == UUID_FICHEIROS) {
            when (valor[0].toInt() and 0x0F) {
                1 -> {
                    require(estadoOk(valor[3])) { "leitura recusada: ${valor[3]}" }
                    require(valor[1] == minor && valor[2] == major) { "handle errado na leitura" }
                    tamanho = valor.le().getInt(4)
                    buffer = ByteBuffer.allocate(tamanho)
                    if (cifrado) {
                        chave = SecretKeySpec(r.chave, "AES")
                        ivOriginal = ivFicheiro(r)
                    }
                }
                8 -> {
                    feito = true
                    val dados = requireNotNull(conteudo) { "leitura sem dados" }
                    require(crc32(dados) == valor.le().getInt(8)) { "CRC errado na leitura" }
                    aoLer(dados)
                }
            }
        } else if (uuid == UUID_DADOS) {
            val b = buffer ?: return
            val claro = if (!cifrado) valor else {
                val cifra = Cipher.getInstance("AES/CTR/NoPadding")
                var resultado: ByteArray? = null
                if (pacotes == 1) {
                    for (tentativa in 0x1e until 0x30) {
                        cifra.init(Cipher.DECRYPT_MODE, chave, IvParameterSpec(somarIv(ivOriginal, tentativa)))
                        val r1 = cifra.doFinal(valor)
                        val esperado = if (b.position() + r1.size - 1 == tamanho) 0x81.toByte() else 0x01.toByte()
                        resultado = r1
                        if (r1[0] == esperado) { incremento = tentativa; break }
                    }
                } else {
                    cifra.init(Cipher.DECRYPT_MODE, chave, IvParameterSpec(somarIv(ivOriginal, incremento * pacotes)))
                    resultado = cifra.doFinal(valor)
                }
                pacotes++
                resultado!!
            }
            b.put(claro, 1, claro.size - 1)
            if (claro[0].toInt() and 0x80 != 0) conteudo = b.array()
        }
    }
}

/** Tira o cabeçalho de 12 bytes e o CRC de 4 de um ficheiro lido. */
fun semCabecalho(ficheiro: ByteArray): ByteArray = ficheiro.copyOfRange(12, ficheiro.size - 4)

class ApagarFicheiro(private val handle: Short) : Pedido() {
    private var feito = false
    override fun dados(r: Relogio): ByteArray = le(3).put(0x0B).putShort(handle).array()
    override val terminado get() = feito
    override fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {
        require(uuid == UUID_FICHEIROS && valor.size == 4 && valor[0] == 0x8B.toByte()) { "resposta errada ao apagar" }
        require(valor.le().getShort(1) == handle && estadoOk(valor[3])) { "apagar recusado" }
        feito = true
    }
}

/**
 * Autenticação com a chave do relógio: troca de números aleatórios cifrados com AES-CBC.
 * Os números ficam no [Relogio] e servem de IV aos ficheiros cifrados.
 */
class VerificarChave(private val aoVerificar: (Boolean) -> Unit) : Pedido(UUID_AUTENTICACAO) {
    private var feito = false
    private val meu = ByteArray(8).also { SecureRandom().nextBytes(it) }

    override fun dados(r: Relogio): ByteArray = byteArrayOf(0x02, 0x01, 0x01) + meu
    override val terminado get() = feito
    override fun falhou() { if (!feito) { feito = true; aoVerificar(false) } }

    override fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {
        when (valor[1].toInt()) {
            1 -> {
                val chave = SecretKeySpec(r.chave, "AES")
                val zero = IvParameterSpec(ByteArray(16))
                val cifra = Cipher.getInstance("AES/CBC/NoPadding")
                cifra.init(Cipher.DECRYPT_MODE, chave, zero)
                val resultado = cifra.doFinal(valor.copyOfRange(4, 20))
                r.numeroRelogio = resultado.copyOfRange(0, 8)
                r.numeroTelefone = meu
                cifra.init(Cipher.ENCRYPT_MODE, chave, zero)
                val troca = resultado.copyOfRange(8, 16) + resultado.copyOfRange(0, 8)
                r.gatt?.escrever(UUID_AUTENTICACAO, byteArrayOf(2, 2, 1) + cifra.doFinal(troca))
            }
            2 -> {
                feito = true
                aoVerificar(estadoOk(valor[2]))
            }
        }
    }
}

/** Pergunta, responde por um byte: [pergunta] em [uuid], resposta com [tamanho] e o prefixo. */
class Pergunta(
    uuid: UUID,
    private val pergunta: ByteArray,
    private val prefixo: ByteArray,
    private val tamanho: Int,
    private val aoResponder: (Byte?) -> Unit,
) : Pedido(uuid) {
    private var feito = false
    override fun dados(r: Relogio) = pergunta
    override val terminado get() = feito
    override fun falhou() { if (!feito) { feito = true; aoResponder(null) } }
    fun desistir() = falhou()

    override fun resposta(r: Relogio, uuid: UUID, valor: ByteArray) {
        require(uuid == this.uuid && valor.size == tamanho) { "resposta inesperada" }
        require(valor.copyOfRange(0, prefixo.size).contentEquals(prefixo)) { "resposta inesperada" }
        feito = true
        aoResponder(valor[tamanho - 1])
    }
}
