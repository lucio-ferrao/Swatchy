package org.ferrao.swatchy

import android.content.Context
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.util.Log

/**
 * A lista do ecrã inicial do Keyarchy (o teclado e ecrã inicial do telemóvel), pelo fornecedor que ele dá à Swatchy
 * (HomeEntriesProvider): as notificações e as entradas do calendário, pela ordem em que ele as mostra, sem os calendários
 * desligados nem os eventos que lá se afastaram.
 */
class Keyarchy(private val contexto: Context) {
    sealed interface Entrada

    /**
     * Uma notificação da barra de estado, pela chave (a mesma do [Ouvinte.Pendente.chave]), com o [titulo] (ou o nome da
     * app, se não tiver) e o [texto] que o Keyarchy tem, os nomes dos [botoes] onde ele os mostra (nas apps ligadas nas
     * "Ações das notificações" dele), se é [dispensavel], o [nome] curto que ele põe junto do ícone com o ecrã apagado,
     * o [icone] da barra de estado (branco) e [quando] chegou.
     */
    data class Notificacao(val chave: String, val titulo: String, val texto: String, val botoes: List<String>,
                           val dispensavel: Boolean, val nome: String, val icone: Icon?, val quando: Long) : Entrada

    /**
     * Uma entrada do calendário: um evento com hora (com [inicio] e [fim]), de dia inteiro ou um aniversário, com o
     * [titulo] e o [detalhe] que o Keyarchy mostra por baixo (o calendário, o dia); a [chave] é a do Keyarchy.
     */
    data class Evento(val tipo: Tipo, val chave: String, val titulo: String, val detalhe: String, val inicio: Long, val fim: Long) :
        Entrada

    enum class Tipo { HORA, DIA, ANOS }

    /** O fornecedor do Keyarchy instalado (o de debug ou o outro), ou null se não houver. */
    private fun uri(): Uri? = PACOTES.map { "$it.home" }
        .firstOrNull { contexto.packageManager.resolveContentProvider(it, 0) != null }
        ?.let { Uri.parse("content://$it/entries") }

    /** A lista, pela ordem do Keyarchy, ou null se ele não responder. */
    fun lista(): List<Entrada>? {
        val uri = uri() ?: return null
        return try {
            contexto.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val lista = ArrayList<Entrada>()
                while (c.moveToNext()) {
                    val chave = c.getString(1) ?: continue
                    val tipo = when (c.getString(0)) {
                        "notification" -> {
                            val icone = c.getBlob(9)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let(Icon::createWithBitmap)
                            lista.add(Notificacao(chave, c.getString(2).orEmpty(), c.getString(3).orEmpty(),
                                c.getString(6).orEmpty().split('\n').filter { it.isNotEmpty() }, c.getInt(7) == 1,
                                c.getString(8).orEmpty(), icone, c.getLong(10)))
                            continue
                        }
                        "event" -> Tipo.HORA
                        "day" -> Tipo.DIA
                        "birthday" -> Tipo.ANOS
                        else -> continue
                    }
                    lista.add(Evento(tipo, chave, c.getString(2).orEmpty(), c.getString(3).orEmpty(), c.getLong(4), c.getLong(5)))
                }
                Log.i(TAG, "lista do Keyarchy: ${lista.size} entradas, ${lista.count { it is Evento }} do calendário")
                lista
            }
        } catch (e: Exception) {
            Log.w(TAG, "a lista do Keyarchy falhou", e)
            null
        }
    }

    /** Afasta o evento da lista do Keyarchy, como o deslizar lá; fica no calendário. */
    fun dispensar(chave: String) {
        val uri = uri() ?: return
        try {
            contexto.contentResolver.delete(uri, chave, null)
        } catch (e: Exception) {
            Log.w(TAG, "o Keyarchy não dispensou o evento", e)
        }
    }

    /** Dispensa a notificação [chave] pelo Keyarchy, como o deslizar na barra de estado. */
    fun dispensarNotificacao(chave: String) {
        pedir("dismiss", chave, Bundle())
    }

    /** Carrega no [botao] da notificação [chave] pelo Keyarchy; false se ela ou o botão já lá não estiverem. */
    fun carregar(chave: String, botao: String): Boolean =
        pedir("press", chave, Bundle().apply { putString("button", botao) })

    /** Um pedido ao Keyarchy ([metodo] do fornecedor) sobre a notificação [chave]; false se ele não o fez. */
    private fun pedir(metodo: String, chave: String, extras: Bundle): Boolean {
        val uri = uri() ?: return false
        return try {
            contexto.contentResolver.call(uri, metodo, chave, extras)?.getBoolean("done") == true
        } catch (e: Exception) {
            Log.w(TAG, "o Keyarchy recusou o pedido $metodo", e)
            false
        }
    }

    /**
     * Segue as mudanças da lista que o Keyarchy avisa (o calendário, um evento afastado, as notificações); false se ele
     * não estiver lá.
     */
    fun seguir(observador: ContentObserver): Boolean {
        val uri = uri() ?: return false
        return try {
            contexto.contentResolver.registerContentObserver(uri, false, observador)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "não dá para seguir o Keyarchy", e)
            false
        }
    }

    companion object {
        private const val TAG = "Swatchy.Keyarchy"
        /** O Keyarchy de debug (o que está no telemóvel) e o outro. */
        private val PACOTES = listOf("org.ferrao.homekey.debug", "org.ferrao.homekey")
    }
}
