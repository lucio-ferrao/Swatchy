package org.ferrao.swatchy

import android.graphics.Bitmap
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Publica no Home Assistant, para se ler sem capturas, o fim do registo ([Definicoes.registoApps]) em [ENTIDADE_REGISTO]
 * e o fundo à vista no relógio em [ENTIDADE_FUNDO]. O estado de cada uma é a hora da publicação; o atributo `linhas`
 * leva as últimas linhas, das mais antigas para as mais recentes, até [MAXIMO_BYTES] (acima de 16 KB o HA não guarda os
 * atributos no histórico e avisa a cada publicação), e o atributo `png` o fundo como o ecrã do relógio o mostra
 * ([Mostrador.noEcra]), em base64, sem os ponteiros (sem fundo à vista, não vai). Cada publicação substitui a anterior, e
 * as entidades não sobrevivem a um reinício do HA.
 */
object PublicarRegisto {
    /** Devolve quantas linhas do registo foram. */
    fun publicar(defs: Definicoes, fundo: Bitmap?): Int {
        val token = defs.tokenHa() ?: throw IOException("falta o token do Home Assistant")
        val base = defs.haEndereco ?: throw IOException("falta o endereço do Home Assistant")
        val hora = LocalDateTime.now().format(HORA)
        val todas = defs.registoApps?.takeIf { it.exists() }?.readLines().orEmpty()
        var bytes = 0
        val linhas = todas.asReversed().takeWhile { bytes += it.toByteArray().size + 4; bytes <= MAXIMO_BYTES }.asReversed()
        publicarEstado(base, token, ENTIDADE_REGISTO, hora,
            JSONObject().put("friendly_name", "Registo da Swatchy").put("linhas", JSONArray(linhas)))
        val png = fundo?.let {
            val b = ByteArrayOutputStream()
            Mostrador.noEcra(it).compress(Bitmap.CompressFormat.PNG, 100, b)
            Base64.encodeToString(b.toByteArray(), Base64.NO_WRAP)
        }
        publicarEstado(base, token, ENTIDADE_FUNDO, hora,
            JSONObject().put("friendly_name", "Fundo da Swatchy").put("png", png))
        return linhas.size
    }

    private fun publicarEstado(base: String, token: String, entidade: String, estado: String, atributos: JSONObject) {
        val corpo = JSONObject().put("state", estado).put("attributes", atributos)
        val c = URL("$base/api/states/$entidade").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 30_000
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(corpo.toString().toByteArray()) }
            if (c.responseCode !in 200..201) throw IOException("$entidade: HTTP ${c.responseCode}")
        } finally {
            c.disconnect()
        }
    }

    private const val ENTIDADE_REGISTO = "sensor.swatchy_registo"
    private const val ENTIDADE_FUNDO = "sensor.swatchy_fundo"
    private const val MAXIMO_BYTES = 15_000
    private val HORA = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
}
