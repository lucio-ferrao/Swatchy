package org.ferrao.swatchy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Alarme do relógio. [dias]: bit 0 = domingo … bit 6 = sábado; 0 = só uma vez. */
data class Alarme(val hora: Int, val minuto: Int, val dias: Int, val titulo: String, val ligado: Boolean = true)

class Definicoes(private val contexto: Context) {
    private val prefs = contexto.getSharedPreferences("swatchy", Context.MODE_PRIVATE)

    /**
     * Importa a chave posta por adb na pasta externa da app (writable pelo adb), copiando-a para
     * files/chave (que só a própria app pode escrever: o SELinux bloqueia o run-as). Apaga a externa.
     */
    fun importarChaveExterna() {
        val ext = File(contexto.getExternalFilesDir(null), "chave")
        if (!ext.exists()) return
        val hex = ext.readText().trim().removePrefix("0x")
        if (hex.matches(Regex("[0-9a-fA-F]{32}"))) File(contexto.filesDir, "chave").writeText(hex)
        ext.delete()
    }

    /** O endereço do Home Assistant ("https://casa.exemplo:8123"), sem barra no fim; null até se pôr nas Definições. */
    var haEndereco: String?
        get() = texto("ha_endereco")?.trimEnd('/')
        set(v) = guardarTexto("ha_endereco", v?.trim()?.trimEnd('/'))

    /** As entidades da caldeira no Home Assistant, para o menu do relógio ([Caldeira]). */
    var caldeiraSonda: String?
        get() = texto("caldeira_sonda")
        set(v) = guardarTexto("caldeira_sonda", v)
    var caldeiraBanhos: String?
        get() = texto("caldeira_banhos")
        set(v) = guardarTexto("caldeira_banhos", v)
    var caldeiraAquecer: String?
        get() = texto("caldeira_aquecer")
        set(v) = guardarTexto("caldeira_aquecer", v)
    var caldeiraAlvo: String?
        get() = texto("caldeira_alvo")
        set(v) = guardarTexto("caldeira_alvo", v)

    /** A pessoa no Home Assistant (person.…), para o ecrã da caldeira só em casa ([Withings]); sem ela, sempre. */
    var pessoaHa: String?
        get() = texto("pessoa_ha")
        set(v) = guardarTexto("pessoa_ha", v)

    /** O interruptor de ensaio das automações de voz no Home Assistant ([Voz]); sem ele, a voz não faz comandos. */
    var vozEnsaio: String?
        get() = texto("voz_ensaio")
        set(v) = guardarTexto("voz_ensaio", v)

    private fun texto(chave: String) = prefs.getString(chave, null)?.trim()?.ifEmpty { null }
    private fun guardarTexto(chave: String, v: String?) =
        prefs.edit().putString(chave, v?.trim()?.ifEmpty { null }).apply()

    /** Token do Home Assistant posto por adb na pasta externa (hass_token): passa para files/ e apaga-se. */
    fun importarTokenHaExterno() {
        val ext = File(contexto.getExternalFilesDir(null), "hass_token")
        if (!ext.exists()) return
        val t = ext.readText().trim()
        if (t.isNotEmpty()) File(contexto.filesDir, "hass_token").writeText(t)
        ext.delete()
    }

    fun tokenHa(): String? = File(contexto.filesDir, "hass_token").takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null }

    /** Chave de 16 bytes, posta por adb em files/chave (32 algarismos hexadecimais). */
    fun chave(): ByteArray? {
        val f = File(contexto.filesDir, "chave")
        if (!f.exists()) return null
        val hex = f.readText().trim().removePrefix("0x")
        if (!hex.matches(Regex("[0-9a-fA-F]{32}"))) return null
        return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    var endereco: String?
        get() = prefs.getString("endereco", null)
        set(v) = prefs.edit().putString("endereco", v).apply()


    var alarmes: List<Alarme>
        get() {
            val a = JSONArray(prefs.getString("alarmes", "[]")!!)
            return (0 until a.length()).map {
                val o = a.getJSONObject(it)
                Alarme(o.getInt("h"), o.getInt("m"), o.getInt("d"), o.getString("t"), o.optBoolean("l", true))
            }
        }
        set(v) = prefs.edit().putString("alarmes", JSONArray(v.map {
            JSONObject().put("h", it.hora).put("m", it.minuto).put("d", it.dias).put("t", it.titulo).put("l", it.ligado)
        }).toString()).apply()

    /** Só se mexe nos alarmes do relógio depois de serem definidos nesta app. */
    val alarmesDefinidos get() = prefs.contains("alarmes")

    var appsRelogio: List<String>
        get() = prefs.getString("apps_relogio", "")!!.split(',').filter { it.isNotEmpty() }
        set(v) = prefs.edit().putString("apps_relogio", v.joinToString(",")).apply()

    /**
     * Registo das apps do relógio, na pasta externa da Swatchy (lê-se por adb e no ecrã da app): cada envio de uma app
     * ou mostrador, a lista de apps com os handles quando muda, as que desaparecem, os comandos e a confirmação de
     * cada um, os pedidos que falham, as notificações que entram na lista e saem dela, com o motivo da saída, e as
     * ignoradas, o fundo (cada troca de mostrador e os erros a desenhá-lo), os comandos que chegam do relógio (pedidos
     * das apps, música, chamadas) e os de voz, com o que se ouviu e a resposta (dos ditados, só o destinatário). O fim
     * publica-se no Home Assistant ([PublicarRegisto]).
     */
    val registoApps: File? get() = contexto.getExternalFilesDir(null)?.let { File(it, "apps.log") }

    /** O registo do Withings, à parte do do Fossil ([registoApps]). */
    val registoWithings: File? get() = contexto.getExternalFilesDir(null)?.let { File(it, "withings-registo.log") }

    /** Cada mensagem trocada com o Withings ([Withings.registarMensagem]). */
    val mensagensWithings: File? get() = contexto.getExternalFilesDir(null)?.let { File(it, "withings.log") }

    /** Apps e mostradores enviados ao relógio desde que se conta, para situar quando as apps desaparecem. */
    var enviosApps: Int
        get() = prefs.getInt("envios_apps", 0)
        set(v) = prefs.edit().putInt("envios_apps", v).apply()

    /** Modo ao contrário: os ponteiros andam no sentido contrário, e o fundo vai espelhado (Mostrador). */
    var aoContrario: Boolean
        get() = prefs.getBoolean("ao_contrario", false)
        set(v) = prefs.edit().putBoolean("ao_contrario", v).apply()

    /** O endereço do Withings emparelhado pela Swatchy, que liga em paralelo com o Fossil ([endereco]). */
    var withings: String?
        get() = prefs.getString("withings", null)
        set(v) = prefs.edit().putString("withings", v).apply()

    /** O endereço do Withings com os ponteiros acertados, a primeira fase da instalação ([Withings.calibrar]). */
    var withingsCalibrado: String?
        get() = prefs.getString("withings_calibrado", null)
        set(v) = prefs.edit().putString("withings_calibrado", v).apply()

    /** O endereço do Withings já instalado, a segunda fase ([Withings.configurar]). */
    var withingsConfigurado: String?
        get() = prefs.getString("withings_configurado", null)
        set(v) = prefs.edit().putString("withings_configurado", v).apply()

    /** O segredo que a Swatchy gravou no Withings ao instalá-lo e que ele pede em cada ligação ([Withings.desafio]). */
    var withingsSegredo: String?
        get() = prefs.getString("withings_segredo", null)
        set(v) = prefs.edit().putString("withings_segredo", v).apply()

    var firmware: String?
        get() = prefs.getString("firmware", null)
        set(v) = prefs.edit().putString("firmware", v).apply()

    var bateria: Int
        get() = prefs.getInt("bateria", -1)
        set(v) = prefs.edit().putInt("bateria", v).apply()

    /** Passos do dia segundo o próprio relógio, com a data (dia do ano) a que se referem. */
    var passos: Pair<Int, Int>
        get() = prefs.getInt("passos_dia", -1) to prefs.getInt("passos", 0)
        set(v) = prefs.edit().putInt("passos_dia", v.first).putInt("passos", v.second).apply()

    var ultimaSincronizacao: Long
        get() = prefs.getLong("ultima_sinc", 0)
        set(v) = prefs.edit().putLong("ultima_sinc", v).apply()
}
