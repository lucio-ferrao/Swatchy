package org.ferrao.swatchy

import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * O "não incomodar" do telemóvel, que a app do menu do relógio (relogio/menuSwatchyApp) troca ([trocarNaoIncomodar]), e o
 * menu do mostrador ([estrutura]), vazio: os toques longos não fazem nada, e o mostrador só o recebe para vibrar.
 */
class Menu(private val contexto: Context) {

    /**
     * Troca o "não incomodar" e devolve o texto que o relógio mostra. Sem a associação de relógio ([registado]) o
     * Android 15+ não deixa mexer no "não incomodar" do telemóvel: criava um modo à parte, só da Swatchy. Por isso, sem
     * ela, não se pede nada.
     */
    fun trocarNaoIncomodar(): String {
        if (!registado(contexto)) return "Falta registar a Swatchy como app do relógio"
        val ouvinte = Nucleo.ouvinte ?: return "Sem acesso às notificações"
        return if (ouvinte.trocarNaoIncomodar()) "Não incomodar ligado" else "Não incomodar desligado"
    }

    companion object {
        /**
         * O menu do mostrador do Gadgetbridge, sem entradas: o mostrador vibra com o padrão de mensagem sempre que o
         * recebe ([Relogio.vibrarSeFaltar]).
         */
        fun estrutura(): JSONObject = JSONObject().put("label", "").put("action_handlers", JSONArray())

        /** A Swatchy está associada a um relógio pelo sistema (app de relógio companheira). */
        fun registado(contexto: Context) = contexto.getSystemService(CompanionDeviceManager::class.java)
            .myAssociations.any { it.deviceProfile == AssociationRequest.DEVICE_PROFILE_WATCH }
    }
}
