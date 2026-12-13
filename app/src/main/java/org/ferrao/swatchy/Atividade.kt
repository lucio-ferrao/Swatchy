package org.ferrao.swatchy

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.ZoneId

/** Um minuto de atividade, como o relógio o regista. */
data class Minuto(
    val epoch: Int,
    val passos: Int,
    val fc: Int,
    val calorias: Int,
    val ativo: Boolean,
    val noPulso: Boolean,
)

/**
 * Ficheiro de atividade (versão 22), transcrito do ActivityFileParser do Gadgetbridge.
 * Só guarda o que a app usa: passos, frequência cardíaca, calorias e se estava no pulso.
 */
object Atividade {
    private class Amostra { var passos = 0; var fc = 0; var calorias = 0; var ativo = false }

    fun ler(ficheiro: ByteArray): List<Minuto> {
        val b = ByteBuffer.wrap(ficheiro).order(ByteOrder.LITTLE_ENDIAN)
        val versao = b.getShort(2).toInt()
        require(versao == 22) { "versão $versao do ficheiro de atividade" }
        return if (semFc(ficheiro)) lerSemFc(b, ficheiro) else lerComFc(b)
    }

    private fun semFc(f: ByteArray): Boolean {
        val x = f[52].toInt() and 0xFF
        return x !in setOf(0xCE, 0xC2, 0xE2, 0xE0, 0xDD, 0xD6, 0xCB, 0xCC, 0xCF)
    }

    private fun lerSemFc(b: ByteBuffer, f: ByteArray): List<Minuto> {
        val lista = ArrayList<Minuto>()
        var tempo = b.getInt(34)
        var pos = 44
        while (pos <= f.size - 4) {
            if (f[pos + 2].toInt() and 0xFF != 0xFF) break
            val a = Amostra()
            variabilidade(f[pos].toInt() and 0xFF, a)
            val flags = f[pos + 3].toInt() and 0xFF
            a.ativo = flags and 0x40 != 0
            lista += Minuto(tempo, a.passos, 0, flags and 0x3F, a.ativo, true)
            tempo += 60
            pos += 4
        }
        return lista
    }

    private fun valido(v: Byte): Boolean = (v.toInt() and 0xFF) in setOf(0xCE, 0xDD, 0xCB, 0xCC, 0xCF, 0xD6, 0xE2)

    private fun lerComFc(b: ByteBuffer): List<Minuto> {
        val lista = ArrayList<Minuto>()
        var tempo = b.getInt(8)
        var noPulso = true
        var atual = Amostra()
        fun fechar() {
            lista += Minuto(tempo, atual.passos, atual.fc, atual.calorias, atual.ativo, noPulso)
            tempo += 60
            atual = Amostra()
        }
        fun registo(baixo: Int) {
            variabilidade(baixo, atual)
            atual.fc = b.get().toInt() and 0xFF
            val cal = b.get().toInt() and 0xFF
            atual.ativo = cal and 0x40 != 0
            atual.calorias = cal and 0x3F
            fechar()
        }
        b.position(52)
        while (b.position() < b.capacity() - 4) {
            when (b.get().toInt() and 0xFF) {
                0xCE -> {
                    val uso = b.get().toInt()
                    noPulso = ((uso and 0b00011000) shr 3) == 1
                    val u1 = b.get().toInt() and 0xFF
                    val u2 = b.get().toInt() and 0xFF
                    if (u1 == 0xE2 && u2 == 0x04) {
                        tempo = b.getInt(); b.getShort(); b.getShort()
                    } else if (u1 == 0xD3) {
                        val info = ByteArray(2).also { b.get(it) }
                        val v1 = b.get().toInt() and 0xFF
                        val v2 = b.get(b.position()).toInt() and 0xFF
                        if (v1 == 0xDF) {
                            b.get()
                            if (info[0].toInt() == 0x08) b.get(ByteArray(11))
                            else if (!valido(b.get(b.position() + 4))) b.get(ByteArray(3))
                        } else if (v1 == 0xE2 && v2 == 0x04) {
                            b.get(ByteArray(13))
                            if (!valido(b.get(b.position()))) b.get(ByteArray(3))
                        } else if (!valido(b.get(b.position() + 4))) {
                            b.get()
                        }
                    } else if (u1 == 0xCF || u1 == 0xDF) {
                        continue
                    } else if (u1 == 0xD6) {
                        b.get(); b.get(ByteArray(3))
                    } else if (u1 == 0xFE && u2 == 0xFE) {
                        if (b.get(b.position()).toInt() and 0xFF == 0xFE) b.get()
                    } else if (valido(b.get(b.position() + 2))) {
                        variabilidade(u1, atual)
                        atual.fc = b.get().toInt() and 0xFF
                        val cal = b.get().toInt() and 0xFF
                        atual.ativo = cal and 0x40 != 0
                        atual.calorias = cal and 0x3F
                        fechar()
                        continue
                    }
                    if (b.position() > b.capacity() - 4) continue
                    val baixo = b.get().toInt() and 0xFF
                    b.get()
                    registo(baixo)
                }
                0xC2 -> b.get(ByteArray(3))
                0xE2 -> {
                    b.get(ByteArray(9))
                    if (!valido(b.get(b.position()))) b.get(ByteArray(6))
                }
                0xE0 -> {
                    try {
                        repeat(14) {
                            b.get()
                            val n = b.get().toInt() and 0xFF
                            b.get(ByteArray(n))
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
                0xDD -> b.get(ByteArray(20))
                0xD6 -> { b.get(); b.get() }
                0xCB, 0xCC, 0xCF -> b.get()
            }
        }
        return lista
    }

    private fun variabilidade(baixo: Int, a: Amostra) {
        a.passos = if (baixo and 1 == 1) baixo and 0b1110 else baixo and 0b11111110
    }
}

/** Registo local dos minutos (o relógio apaga o ficheiro depois de o entregar). */
class Historico(pasta: File) {
    private val ficheiro = File(pasta, "atividade.csv")

    fun juntar(minutos: List<Minuto>) {
        if (minutos.isEmpty()) return
        val novo = !ficheiro.exists()
        ficheiro.appendText(buildString {
            if (novo) append("epoch;passos;fc;calorias;ativo;no_pulso\n")
            for (m in minutos) append("${m.epoch};${m.passos};${m.fc};${m.calorias};${if (m.ativo) 1 else 0};${if (m.noPulso) 1 else 0}\n")
        })
    }

    /** Frequência cardíaca de hoje: última medida válida, mínimo e máximo. */
    fun fcHoje(): Triple<Int, Int, Int>? {
        if (!ficheiro.exists()) return null
        val inicio = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val fcs = ficheiro.readLines().drop(1).mapNotNull { linha ->
            val c = linha.split(';')
            val epoch = c[0].toLongOrNull() ?: return@mapNotNull null
            val fc = c[2].toIntOrNull() ?: return@mapNotNull null
            if (epoch >= inicio && fc in 30..220 && c[5] == "1") epoch to fc else null
        }.sortedBy { it.first }.map { it.second }
        if (fcs.isEmpty()) return null
        return Triple(fcs.last(), fcs.min(), fcs.max())
    }
}
