package org.ferrao.swatchy

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import java.io.ByteArrayOutputStream

/** Ícones das notificações no formato do ecrã do relógio (2 bits por píxel + transparência, RLE). */
object Imagens {
    const val LADO = 24

    class Icone(val nome: String, val dados: ByteArray, val largura: Int, val altura: Int)

    fun icone(nome: String, desenho: Drawable): Icone {
        val w = desenho.intrinsicWidth.takeIf { it > 0 } ?: LADO
        val h = desenho.intrinsicHeight.takeIf { it > 0 } ?: LADO
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        desenho.setBounds(0, 0, w, h)
        desenho.draw(Canvas(bmp))
        val final = if (w > LADO || h > LADO) Bitmap.createScaledBitmap(bmp, LADO, LADO, true) else bmp
        return Icone(nome, rle(doisBits(final)), minOf(w, LADO), minOf(h, LADO))
    }

    private fun doisBits(bmp: Bitmap): ByteArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return ByteArray(px.size) { i ->
            val c = px[i]
            var mono = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
            mono = mono shr 6
            mono = mono or ((((Color.alpha(c) and 0xFF) shr 4).inv()) and 0b1100)
            mono.toByte()
        }
    }

    private fun rle(dados: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(dados.size * 2)
        var ultimo = dados[0].toInt()
        var conta = 1
        var atual: Byte = -1
        for (i in 1 until dados.size) {
            atual = dados[i]
            if (atual.toInt() != ultimo || conta >= 255) {
                out.write(conta)
                out.write(dados[i - 1].toInt())
                conta = 1
                ultimo = dados[i].toInt()
            } else {
                conta++
            }
        }
        out.write(conta)
        out.write(atual.toInt())
        return out.toByteArray()
    }

    /** Ficheiro de ícones (handle 0x0701): nome, dimensões, imagem e 0xFFFF por ícone. */
    fun ficheiro(icones: List<Icone>): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in icones) {
            val nome = i.nome.toByteArray()
            val tamanho = nome.size + 3 + i.dados.size + 2
            out.write(
                le(2 + tamanho).putShort(tamanho.toShort()).put(nome).put(0)
                    .put(i.largura.toByte()).put(i.altura.toByte()).put(i.dados)
                    .put(0xFF.toByte()).put(0xFF.toByte()).array()
            )
        }
        return out.toByteArray()
    }
}
