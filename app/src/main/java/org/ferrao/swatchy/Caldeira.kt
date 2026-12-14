package org.ferrao.swatchy

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * A caldeira no Home Assistant, para a opção do menu do relógio (relogio/menuSwatchyApp), com as entidades das
 * [Definicoes]: a temperatura da sonda, os banhos que faltam e o "Aquecer agora", que aquece até à temperatura alvo.
 * Os pedidos esperam pela resposta: chamar fora da thread do relógio.
 */
class Caldeira(private val defs: Definicoes) {
    /** A [temperatura] da sonda, em graus, os [banhos] que faltam e se o "Aquecer agora" está ligado ([aAquecer]). */
    data class Estado(val temperatura: Int, val banhos: Int, val aAquecer: Boolean)

    fun estado() = Estado(temperatura(), ler(entidade(defs.caldeiraBanhos, "banhos")).toDouble().roundToInt(),
        ler(entidade(defs.caldeiraAquecer, "aquecer agora")) == "on")

    /** A temperatura da sonda, em graus. */
    fun temperatura() = ler(entidade(defs.caldeiraSonda, "sonda")).toDouble().roundToInt()

    /** O estado de outra [entidade] do mesmo Home Assistant: a pessoa, para o ecrã da caldeira só em casa. */
    fun estado(entidade: String) = ler(entidade)

    /** Liga o "Aquecer agora" e devolve o que o relógio mostra ("A aquecer até 45 °C"). */
    fun aquecer(): String {
        val c = pedido("/api/services/input_boolean/turn_on")
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            val aquecer = entidade(defs.caldeiraAquecer, "aquecer agora")
            c.outputStream.use { it.write(JSONObject().put("entity_id", aquecer).toString().toByteArray()) }
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("aquecer: HTTP ${c.responseCode}")
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
        return "A aquecer até ${ler(entidade(defs.caldeiraAlvo, "temperatura alvo")).toDouble().roundToInt()} °C"
    }

    private fun ler(entidade: String): String {
        val c = pedido("/api/states/$entidade")
        try {
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("$entidade: HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.use { String(it.readBytes()) }).getString("state")
        } finally {
            c.disconnect()
        }
    }

    private fun pedido(caminho: String): HttpURLConnection {
        val base = defs.haEndereco ?: throw IOException("falta o endereço do Home Assistant")
        val token = defs.tokenHa() ?: throw IOException("falta o token do Home Assistant")
        return (URL(base + caminho).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $token")
        }
    }

    /** A entidade [e] das Definições, ou o erro que diz qual falta ([nome]). */
    private fun entidade(e: String?, nome: String) = e ?: throw IOException("falta a entidade da caldeira: $nome")
}
