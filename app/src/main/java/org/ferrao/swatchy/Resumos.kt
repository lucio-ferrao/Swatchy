package org.ferrao.swatchy

import android.os.Handler
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Resume o título e o texto das notificações que não cabem no ecrã da app das notificações ([EcraNotificacoes]), com
 * um modelo do llama-server do Corsair. A Swatchy não fala com o Corsair: chama os `rest_command` `llama_modelos` e
 * `llama_conversa` do Home Assistant das [Definicoes], com o token dela, e o HA passa os pedidos ao llama-server na
 * rede de casa. Usa o modelo que já estiver no router (que só guarda um), para não tirar o de outro trabalho; sem
 * nenhum, o [MODELO]. O pedido corre numa thread própria; [pronto] é chamado na thread do [handler] quando um resumo
 * chega.
 */
class Resumos(private val defs: Definicoes, private val handler: Handler, private val pronto: () -> Unit) {
    /** Por título e texto originais: o resumo, ou null enquanto não chega ou se falhou; só os mais recentes. */
    private val resumos = object : LinkedHashMap<Pair<String, String>, Pair<String, String>?>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Pair<String, String>?>) =
            size > MAXIMO
    }

    /** O resumo (título e texto) de [titulo] e [texto], se já houver; senão pede-o, uma vez só, e devolve null. */
    fun resumo(titulo: String, texto: String): Pair<String, String>? {
        val chave = titulo to texto
        if (chave !in resumos) {
            resumos[chave] = null
            pedir(chave)
        }
        return resumos[chave]
    }

    private fun pedir(chave: Pair<String, String>) {
        val t0 = System.currentTimeMillis()
        Thread({
            val r = try {
                resumir(chave.first, chave.second)
            } catch (ex: Exception) {
                Log.w(TAG, "resumo falhou em ${System.currentTimeMillis() - t0} ms: $ex")
                null
            }
            if (r != null) handler.post {
                resumos[chave] = r
                pronto()
            }
        }, "resumo").start()
    }

    private fun resumir(titulo: String, texto: String): Pair<String, String> {
        val t0 = System.currentTimeMillis()
        val modelos = chamar("llama_modelos", JSONObject()).getJSONArray("data")
        val modelo = (0 until modelos.length()).map { modelos.getJSONObject(it) }
            .firstOrNull { it.optJSONObject("status")?.optString("value") != "unloaded" }?.optString("id") ?: MODELO
        val pedido = JSONObject()
            .put("model", modelo)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", INSTRUCOES))
                .put(JSONObject().put("role", "user").put("content", "Título: $titulo\nTexto: $texto")))
            .put("temperature", 0.2)
            .put("max_tokens", 200)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .put("response_format", JSONObject().put("type", "json_schema")
                .put("json_schema", JSONObject().put("name", "resumo").put("schema", JSONObject(ESQUEMA))))
        val r = chamar("llama_conversa", JSONObject().put("pedido", pedido))
        val j = JSONObject(r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
        val resumo = j.getString("titulo").trim() to j.getString("texto").trim()
        Log.i(TAG, "resumo com $modelo em ${System.currentTimeMillis() - t0} ms: " +
            "${titulo.length}+${texto.length} → ${resumo.first.length}+${resumo.second.length} caracteres")
        return resumo
    }

    /** Chama o `rest_command` [nome] do HA com [dados] e devolve o JSON que o llama-server respondeu. */
    private fun chamar(nome: String, dados: JSONObject): JSONObject {
        val token = defs.tokenHa() ?: throw IOException("falta o token do Home Assistant")
        val base = defs.haEndereco ?: throw IOException("falta o endereço do Home Assistant")
        val c = URL("$base/api/services/rest_command/$nome?return_response").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 90_000   // o modelo pode ter de carregar
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(dados.toString().toByteArray()) }
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("$nome: HTTP ${c.responseCode}")
            val r = JSONObject(c.inputStream.bufferedReader().readText()).getJSONObject("service_response")
            if (r.optInt("status") != HttpURLConnection.HTTP_OK) throw IOException("$nome: llama-server ${r.optInt("status")}")
            return r.getJSONObject("content")
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val TAG = "Swatchy.Resumos"
        private const val MAXIMO = 50
        /** O modelo quando o router não tem nenhum: o Gemma 4 26B (A4B) é o mais rápido dos que lá estão. */
        private const val MODELO = "gemma4-26b"
        /** Os limites seguem o ecrã ([EcraNotificacoes]): título de 146 px e sete linhas com ~1050 px úteis, a 21 px. */
        private const val INSTRUCOES =
            "Resumes notificações do telemóvel para o ecrã minúsculo de um relógio. Responde só com o JSON pedido, " +
            "em português de Portugal. O título tem no máximo 12 caracteres: quem escreve, o grupo ou o assunto, " +
            "encurtado se for comprido (vazio se o original for vazio). O texto tem no máximo 70 caracteres e diz o " +
            "essencial; se houver várias mensagens, junta-as. Mantém nomes, números, horas e datas. Não acrescentes " +
            "nada que não esteja na notificação."
        private const val ESQUEMA =
            """{"type":"object","properties":{"titulo":{"type":"string"},"texto":{"type":"string"}},""" +
            """"required":["titulo","texto"],"additionalProperties":false}"""
    }
}
