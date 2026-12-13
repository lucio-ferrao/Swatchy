package org.ferrao.swatchy

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.graphics.drawable.toBitmap

/**
 * Segue as notificações que alertam no telemóvel: cada pendente põe o seu ícone no fundo do relógio e vai para a app
 * das notificações, e cada uma nova faz o relógio vibrar. As notificações em si não vão para o relógio.
 */
class Ouvinte : NotificationListenerService() {
    /**
     * Uma notificação pendente: o ícone da barra de estado e o [nome] por baixo dele no fundo, o título e as mensagens
     * para a app das notificações, a chave e a hora ([Notification.when]), que dá a ordem e o tom no
     * fundo. Nas conversas cada mensagem é um elemento de [mensagens]; nas outras vai o texto todo num só. [responde]:
     * tem resposta no telemóvel ([acaoDeResposta]); [dispensavel]: o Android deixa dispensá-la.
     */
    /** Uma notificação que alerta; [nomeInteiro] é o [nome] sem encurtar ("Ana Maria Silva"), para o Withings. */
    data class Pendente(
        val icone: Icon?, val nome: String, val titulo: String, val mensagens: List<String>, val chave: String, val quando: Long,
        val responde: Boolean, val dispensavel: Boolean, val nomeInteiro: String = nome,
    )

    /** O que se tira de uma notificação ([extrair]). */
    private data class Conteudo(
        val nome: String, val nomeInteiro: String, val titulo: String, val mensagens: List<String>,
    )

    /** As que alertam e continuam na barra, pela chave. */
    private val pendentes = HashMap<String, Pendente>()

    /** As ignoradas já escritas no registo, pela chave, com o motivo: só se volta a escrever se o motivo mudar. */
    private val ignoradas = HashMap<String, String>()

    /**
     * As mensagens de voz passadas a texto: quando uma chega, as notificações são lidas de novo ([transcricaoChegou]).
     */
    private val vozes by lazy { MensagensDeVoz(Definicoes(this)) { transcricaoChegou() } }

    /** Todas, da mais recente para a mais antiga: é a ordem dos ícones no fundo e da app das notificações. */
    @Volatile var lista: List<Pendente> = emptyList()
        private set

    override fun onListenerConnected() {
        Nucleo.ouvinte = this
        Nucleo.musica?.iniciar()
        // As que já estão na barra contam como pendentes (sem vibrar): se a app as voltar a publicar com a mesma hora
        // (o Gmail faz isso às restantes quando se marca um email como lido), não vibram só porque a Swatchy reiniciou.
        runCatching { activeNotifications }.getOrNull()?.forEach { sbn ->
            if (motivo(sbn, ranking(sbn)) != null) return@forEach
            marcarPendente(sbn, extrair(sbn))
        }
        atualizarPendente()
    }

    /**
     * Chegou a transcrição de uma mensagem de voz ([MensagensDeVoz]): as pendentes são lidas de novo, para a trocarem
     * pelo texto, mesmo sem hora nova ([marcarPendente] não mexe nelas).
     */
    private fun transcricaoChegou() {
        runCatching { activeNotifications }.getOrNull()?.forEach { sbn ->
            val p = pendentes[sbn.key] ?: return@forEach
            pendentes[sbn.key] = p.copy(mensagens = extrair(sbn).mensagens)
        }
        atualizarPendente()
    }

    override fun onInterruptionFilterChanged(interruptionFilter: Int) {
        Nucleo.relogio?.atualizarMostrador()
    }

    /** Dispensa a notificação [chave], a pedido do relógio; a que o Android não deixa dispensar fica, e vai para o registo. */
    fun dispensar(chave: String) {
        val sbn = runCatching { getActiveNotifications(arrayOf(chave)) }.getOrNull()?.firstOrNull() ?: return
        if (sbn.isClearable) cancelNotification(chave)
        else Nucleo.registar("notificação por dispensar: " +
            descrever(extrair(sbn, transcrever = false).nome, sbn) + ", o Android não deixa")
    }

    /**
     * Responde à notificação [chave] com [texto] pela resposta da própria notificação, como se se escrevesse no
     * telemóvel; false se ela já saiu da barra, não tem resposta ou a app recusou o pedido.
     */
    fun responder(chave: String, texto: String): Boolean {
        val sbn = runCatching { getActiveNotifications(arrayOf(chave)) }.getOrNull()?.firstOrNull() ?: return false
        val acao = acaoDeResposta(sbn.notification) ?: return false
        val campos = acao.remoteInputs.filter { it.allowFreeFormInput }
        val intent = Intent()
        RemoteInput.addResultsToIntent(campos.toTypedArray(), intent,
            Bundle().apply { campos.forEach { putCharSequence(it.resultKey, texto) } })
        RemoteInput.setResultsSource(intent, RemoteInput.SOURCE_FREE_FORM_INPUT)
        return runCatching { acao.actionIntent.send(this, 0, intent) }
            .onFailure { Log.w(TAG, "${sbn.packageName}: resposta recusada ($it)") }.isSuccess
    }

    /** Liga o "não incomodar" (prioridade) se estiver desligado, senão desliga-o; devolve se fica ligado. */
    fun trocarNaoIncomodar(): Boolean {
        val ligar = currentInterruptionFilter == INTERRUPTION_FILTER_ALL
        requestInterruptionFilter(if (ligar) INTERRUPTION_FILTER_PRIORITY else INTERRUPTION_FILTER_ALL)
        return ligar
    }

    /**
     * Guarda o que a notificação diz; sem título, o nome e o título são o nome da app. Uma atualização com a mesma hora
     * não muda o que lá está (o Gmail, ao marcar um email como lido, troca o texto por "Marcado como lido" e tira a
     * notificação segundos depois).
     */
    private fun marcarPendente(sbn: StatusBarNotification, c: Conteudo) {
        val quando = sbn.notification.`when`
        val anterior = pendentes[sbn.key]
        if (anterior != null && quando <= anterior.quando) return
        val app by lazy { nomeDaApp(sbn) }
        pendentes[sbn.key] = Pendente(icone(sbn), c.nome.ifBlank { app }, c.titulo.ifBlank { app },
            c.mensagens, sbn.key, quando, acaoDeResposta(sbn.notification) != null, sbn.isClearable,
            c.nomeInteiro.ifBlank { app })
    }

    /**
     * A app que publicou a notificação, que o Android junta a cada uma: serve também para as do espaço privado (e de
     * outros perfis), que a Swatchy não encontra pelo nome do pacote.
     */
    private fun infoDaApp(sbn: StatusBarNotification): ApplicationInfo? =
        sbn.notification.extras.getParcelable(INFO_DA_APP, ApplicationInfo::class.java)

    /** O nome da app, como o telemóvel o mostra; vazio se não se conseguir ler. */
    private fun nomeDaApp(sbn: StatusBarNotification): String = runCatching {
        (infoDaApp(sbn) ?: packageManager.getApplicationInfo(sbn.packageName, 0)).loadLabel(packageManager).toString()
    }.getOrDefault("")

    /**
     * O ícone da barra de estado. Os das apps do espaço privado (e de outros perfis) o Android não os carrega, porque os
     * procura pelo nome do pacote: lêem-se dos recursos da app ([infoDaApp]) e guardam-se já desenhados.
     */
    private fun icone(sbn: StatusBarNotification): Icon? {
        val icone = sbn.notification.smallIcon ?: return null
        if (sbn.user == Process.myUserHandle() || icone.type != Icon.TYPE_RESOURCE) return icone
        val info = infoDaApp(sbn) ?: return icone
        return runCatching {
            Icon.createWithBitmap(packageManager.getResourcesForApplication(info).getDrawable(icone.resId, null).toBitmap())
        }.onFailure { Log.w(TAG, "${sbn.packageName}: ícone por ler ($it)") }.getOrDefault(icone)
    }

    /**
     * A ação da notificação que responde com texto livre (o "Responder" do WhatsApp, da MatriX ou das SMS); a que se
     * marca como resposta vem primeiro.
     */
    private fun acaoDeResposta(n: Notification): Notification.Action? = n.actions.orEmpty()
        .filter { a -> a.remoteInputs.orEmpty().any { it.allowFreeFormInput } }
        .maxByOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }

    private fun atualizarPendente() {
        val nova = pendentes.values.sortedByDescending { it.quando }
        if (nova == lista) return
        lista = nova
        Nucleo.relogio?.atualizarLista()
        Nucleo.relogio?.atualizarMostrador()
        Nucleo.withings?.lista(nova)
    }

    private fun ranking(sbn: StatusBarNotification): Ranking? =
        Ranking().takeIf { currentRanking.getRanking(sbn.key, it) }

    /**
     * Porque fica de fora, ou null se passa: contínuas, resumos de grupo e as que não alertam no telemóvel
     * (importância abaixo de DEFAULT; as silenciosas).
     */
    private fun motivo(sbn: StatusBarNotification, ranking: Ranking?): String? = when {
        sbn.isOngoing -> "contínua"
        sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 -> "resumo de grupo"
        ranking != null && ranking.importance < NotificationManager.IMPORTANCE_DEFAULT -> "importância ${ranking.importance}"
        else -> null
    }

    override fun onListenerDisconnected() {
        if (Nucleo.ouvinte === this) Nucleo.ouvinte = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val ranking = ranking(sbn)
        motivo(sbn, ranking)?.let { return ignorada(sbn, it) }
        ignoradas.remove(sbn.key)
        val n = sbn.notification
        val anterior = pendentes[sbn.key]?.quando
        marcarPendente(sbn, extrair(sbn))
        atualizarPendente()
        // Vibra se for nova ou uma atualização com hora mais recente (uma mensagem nova na mesma conversa), mas não com
        // "alertar só uma vez" nem em "não incomodar" (não passa o filtro). O Gmail, ao marcar um email como lido, troca
        // a notificação por "Anular" com a mesma hora e tira-a segundos depois: não vibra.
        val silencioso = ranking != null && !ranking.matchesInterruptionFilter()
        val novidade = anterior == null || (n.`when` > anterior && n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0)
        Log.i(TAG, "${sbn.packageName}: " + when {
            anterior == null -> "nova"
            novidade -> "atualizada com hora nova"
            else -> "atualizada sem novidade"
        } + (if (silencioso) ", não incomodar" else ""))
        if (novidade) Nucleo.registar("notificação ${if (anterior == null) "nova" else "atualizada"}: " +
            descrever(pendentes.getValue(sbn.key).nome, sbn) + if (silencioso) ", não incomodar" else "")
        if (novidade && !silencioso) {
            Nucleo.relogio?.avisar()
            Nucleo.withings?.nova(pendentes.getValue(sbn.key))
        }
    }

    /** Para o registo: o [nome] (o que vai para o relógio) e a app, se for outra ("Rui (WhatsApp)", "Gmail"). */
    private fun descrever(nome: String, sbn: StatusBarNotification): String {
        val app = nomeDaApp(sbn)
        return when {
            nome.isBlank() -> app
            app.isEmpty() || app == nome -> nome
            else -> "$nome ($app)"
        }
    }

    /**
     * Vai para o registo uma vez por notificação e [motivo] (as contínuas atualizam-se a toda a hora). Se a notificação
     * já estava pendente, a versão anterior continua no relógio.
     */
    private fun ignorada(sbn: StatusBarNotification, motivo: String) {
        Log.i(TAG, "${sbn.packageName}: ignorada ($motivo)")
        if (ignoradas.put(sbn.key, motivo) == motivo) return
        Nucleo.registar("notificação ignorada: ${descrever(extrair(sbn, false).nome, sbn)}, " +
            motivo + if (sbn.key in pendentes) " (a anterior continua no relógio)" else "")
    }

    /**
     * Nome, título e mensagens da notificação. O nome vai junto do ícone no fundo: nos grupos o do grupo, nas outras o
     * primeiro nome do título (nas conversas a dois, quem escreve; no Gmail, o remetente; sem título, o nome da app, em
     * [marcarPendente]). Para apps de mensagens (MessagingStyle, como o WhatsApp) tira o texto REAL de cada mensagem que
     * a notificação traz, como o telemóvel as mostra — senão o campo de texto traz o nome do remetente
     * e sairia duplicado ("Ana: Ana"). Nos grupos, cada mensagem leva o nome de quem a enviou. É grupo pela marca
     * que a app põe; só sem ela conta o título de conversa (a MatriX também o dá às conversas a dois, e saía "ana" com
     * "Ana: …"). As pessoas ficam com o primeiro nome ([primeiroNome]); os nomes dos grupos ficam inteiros.
     * Nas outras notificações, o texto expandido (ou o curto) é a única mensagem. Com [transcrever], as mensagens de
     * voz do WhatsApp vão pelo que se disse, quando a transcrição já chegou ([MensagensDeVoz]); sem ele (as que só vão
     * para o registo), nem se pede.
     */
    private fun extrair(sbn: StatusBarNotification, transcrever: Boolean = true): Conteudo {
        val n = sbn.notification
        val extras = n.extras
        fun texto(m: androidx.core.app.NotificationCompat.MessagingStyle.Message): String {
            val t = m.text?.toString().orEmpty()
            return (if (transcrever) vozes.texto(sbn.packageName, m.timestamp, t) else null) ?: t
        }
        val titulo = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val estilo = androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        if (estilo != null) {
            val quemInteiro = estilo.messages.lastOrNull()?.person?.name?.toString()?.let(::semTil)
            val quem = quemInteiro?.let(::primeiroNome)
            val conversa = estilo.conversationTitle?.toString()
            val grupo = if (extras.containsKey(Notification.EXTRA_IS_GROUP_CONVERSATION)) estilo.isGroupConversation
                else conversa != null
            return if (grupo && conversa != null) {  // grupo: título = grupo, mensagens = "remetente: texto"
                Conteudo(conversa, conversa, conversa, estilo.messages.map { m ->
                    val corpo = texto(m)
                    m.person?.name?.toString()?.let { "${primeiroNome(it)}: $corpo" } ?: corpo
                })
            } else {                                 // 1:1: título = contacto, mensagens como estão
                val inteiro = quemInteiro ?: semTil(titulo.ifEmpty { conversa.orEmpty() })
                val contacto = quem ?: primeiroNome(inteiro)
                Conteudo(contacto, inteiro, contacto, estilo.messages.map { texto(it) })
            }
        }
        val corpo = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        return Conteudo(primeiroNome(titulo), semTil(titulo), titulo, listOf(corpo))
    }

    /** O nome sem o "~" com que o WhatsApp marca quem não está nos contactos ("~Rui Costa" → "Rui Costa"). */
    private fun semTil(nome: String) = nome.trim().trimStart('~').trim()

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        ignoradas.remove(sbn.key)
        val p = pendentes.remove(sbn.key) ?: return
        Nucleo.registar("notificação saiu: ${descrever(p.nome, sbn)}, ${porQueSaiu(reason)}")
        atualizarPendente()
    }

    /** Porque saiu uma notificação, pelo motivo que o Android dá; os raros ficam com o número (REASON_* da documentação). */
    private fun porQueSaiu(motivo: Int) = when (motivo) {
        REASON_CLICK -> "aberta"
        REASON_CANCEL -> "dispensada"
        REASON_CANCEL_ALL -> "dispensada ao limpar todas"
        REASON_LISTENER_CANCEL -> "dispensada pela Swatchy ou outra app com acesso às notificações"
        REASON_APP_CANCEL, REASON_APP_CANCEL_ALL -> "retirada pela app"
        REASON_GROUP_SUMMARY_CANCELED -> "saiu com o grupo"
        REASON_SNOOZED -> "adiada"
        REASON_TIMEOUT -> "expirou"
        else -> "motivo $motivo do Android"
    }

    /**
     * Só o primeiro nome de uma pessoa ("Ana Maria Silva" → "Ana", "~Rui Costa" → "Rui", como o WhatsApp
     * mostra quem não está nos contactos), com o começo do nome seguinte se mais de um contacto tiver o mesmo primeiro
     * nome ("Ana Lo", [NomesRepetidos]). Com menos de [LETRAS_PARA_REDUZIR] letras fica inteiro ("A T"); sem letras é
     * um número de telefone, e fica como está.
     */
    private fun primeiroNome(nome: String): String {
        if (nome.none { it.isLetter() }) return nome
        val limpo = nome.trim().trimStart('~').trim()
        if (limpo.count { it.isLetter() } < LETRAS_PARA_REDUZIR) return limpo
        return NomesRepetidos.curto(this, limpo)
    }

    /** Nome de quem está a ligar, tirado da notificação da chamada do marcador. */
    fun quemLiga(): String? = runCatching {
        activeNotifications.firstOrNull { it.notification.category == Notification.CATEGORY_CALL }
            ?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let(::primeiroNome)
    }.getOrNull()

    companion object {
        private const val TAG = "Swatchy.Notificacoes"
        /** Onde o Android põe a [ApplicationInfo] da app nos extras da notificação (Notification.EXTRA_BUILDER_APPLICATION_INFO, escondida). */
        private const val INFO_DA_APP = "android.appInfo"
        private const val LETRAS_PARA_REDUZIR = 6

    }
}
