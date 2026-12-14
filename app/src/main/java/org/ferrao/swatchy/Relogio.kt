package org.ferrao.swatchy

import android.app.NotificationManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import kotlin.concurrent.thread
import java.io.IOException
import android.text.format.DateFormat
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import java.util.UUID

/**
 * O relógio: ligação, fila de pedidos (um de cada vez, como no FossilWatchAdapter do Gadgetbridge)
 * e as funções que a app usa. Tudo corre na thread do [handler].
 */
class Relogio(
    private val contexto: Context,
    private val dispositivo: BluetoothDevice,
    chave: ByteArray,
    private val defs: Definicoes,
    private val eventos: Eventos,
) : Gatt.Ouvinte {

    interface Eventos {
        fun estado(texto: String)
        /** Comando de música vindo do relógio: [MUSICA_TOCAR_PAUSAR] e afins. */
        fun musica(comando: Int)
        fun chamada(atender: Boolean)
        /** A app do telemóvel pediu para o pôr a tocar ([ligar]) ou para parar. */
        fun tocarTelemovel(ligar: Boolean)
        fun atualizado()
    }

    private val thread = HandlerThread("relogio").apply { start() }
    val handler = Handler(thread.looper)
    private val voz = Voz(contexto, defs,
        registar = { texto -> handler.post { registar(texto) } },
        responder = { texto, porEnviar -> handler.post { responderVoz(texto, porEnviar) } })
    private val resumos = Resumos(defs, handler) { agendarLista() }
    private val menu = Menu(contexto)
    private val caldeira = Caldeira(defs)
    private val keyarchy = Keyarchy(contexto)
    /**
     * O Keyarchy avisou que a lista dele mudou (o calendário, um evento afastado, as notificações): a app e o fundo
     * seguem-na; o fundo só se envia se o desenho mudar.
     */
    private val keyarchyMudou = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            agendarLista()
            if (autenticado) enviarFundo()
        }
    }
    var gatt: Gatt? = null
        private set
    var mtu = 23
        private set
    var numeroTelefone = ByteArray(8)
    var numeroRelogio = ByteArray(8)

    private val historico = Historico(contexto.filesDir)
    private var versoes = HashMap<Int, Short>()
    private var firmware = ""
    @Volatile private var autenticado = false

    /** A chave com que se autentica; muda quando vem outra do servidor da Fossil ([chaveDoServidor]). */
    @Volatile var chave = chave
        private set

    private val conta = ContaFossil(contexto)

    /** Já se foi buscar a chave ao servidor depois de uma recusa: se a que veio também for recusada, não se insiste. */
    private var chaveDoServidorTentada = false
    /** A chave veio de uma troca com o relógio ([trocarChave]), não do servidor: só para o registo. */
    private var chaveTrocada = false

    /** O relógio recusou a chave nesta ligação (um reset pode trocá-la): o ecrã oferece negociar outra. */
    @Volatile var chaveRecusada = false
        private set

    /** Ligado e autenticado com a chave: é quando as funções do relógio estão disponíveis. */
    val pronto: Boolean get() = autenticado && gatt?.pronto == true
    private val handlesApps = HashMap<String, List<Int>>()   // app do relógio → bytes dos handles 0x15xx (um por cópia)
    private val apagadas = HashSet<String>()            // apps que a Swatchy apagou: a falta delas não conta
    private var ultimaLista = ""                        // a última lista de apps escrita no [registo]
    private var ultimoEnvio = ""                        // o último envio de uma app ([enviarApp]), para o [registo]

    private val registo = defs.registoApps
    private var musicaAtual: Triple<String, String, String>? = null
    private var indiceJson = 0

    private val fila = ArrayDeque<Pedido>()
    private var atual: Pedido? = null
    private val expirou = Runnable {
        val p = atual
        Log.w(TAG, "pedido sem resposta: $p")
        registar("sem resposta: $p")
        atual = null
        p?.falhou()
        if (atual == null) proximo()
    }

    fun iniciar() = handler.post {
        gatt = Gatt(contexto, dispositivo, handler, this).also { it.ligar() }
        eventos.estado("à procura do relógio")
        keyarchy.seguir(keyarchyMudou)
    }

    /**
     * O Bluetooth do telemóvel desligou-se ou voltou ([ligado]). Ao desligar-se, o processo do Bluetooth morre sem a
     * ligação dar a queda ([Gatt] não recebe nada) e os envios falhavam para sempre: larga-se a ligação e, quando ele
     * volta, liga-se de novo.
     */
    fun bluetooth(ligado: Boolean) = handler.post {
        if (ligado) {
            religar()
        } else {
            largar()
            eventos.estado("Bluetooth desligado")
        }
    }

    /**
     * "Ligar de novo ao relógio" no ecrã: refaz a ligação e a autenticação (e a confirmação no relógio, se a pedir).
     */
    fun ligarDeNovo() = handler.post {
        registar("Fossil: a ligar de novo, a pedido")
        chaveDoServidorTentada = false
        religar()
    }

    /**
     * O relógio recusou a chave: com a [conta] Fossil guardada, vai buscar a dele ao servidor, noutra thread, uma vez
     * por recusa ([chaveDoServidorTentada]); se for outra, passa a usá-la e liga-se de novo. Sem o número de série do
     * relógio, só serve uma conta com um relógio.
     */
    private fun chaveDoServidor() {
        if (chaveDoServidorTentada || conta.email == null) return
        chaveDoServidorTentada = true
        registar("Fossil: a pedir a chave deste relógio ao servidor da Fossil, com a tua conta")
        thread {
            val nova = try {
                val chaves = conta.chaves()
                chaves.values.singleOrNull() ?: throw IOException("a conta tem ${chaves.size} chaves de relógios")
            } catch (e: Exception) {
                handler.post { registar("Fossil: não deu para pedir a chave ao servidor da Fossil ($e)") }
                return@thread
            }
            handler.post {
                if (nova.contentEquals(chave)) {
                    registar("Fossil: o servidor da Fossil tem a mesma chave que o relógio recusou (o relógio fez " +
                        "reset); a trocar uma chave nova com o relógio, como a app da Fossil")
                    trocarChave()
                    return@post
                }
                Negociacao.guardar(contexto, nova)
                chave = nova
                registar("Fossil: o servidor da Fossil tem uma chave nova para este relógio; a ligar de novo com ela")
                religar()
            }
        }
    }

    private fun largar() {
        handler.removeCallbacks(arranquePreso)
        gatt?.fechar()
        gatt = null
        desligado()
    }

    /**
     * O relógio fez reset e o servidor da Fossil ainda tem a chave antiga: troca-se uma nova com ele como a app da
     * Fossil faz ([Negociacao] com a [conta]: o desafio da chave de fábrica pelo servidor e depois a troca de chaves).
     * A ligação é largada enquanto dura (falam os dois com o relógio); no fim, com a chave nova ou sem ela, liga-se de
     * novo. Uma vez por recusa, como o [chaveDoServidor].
     */
    private fun trocarChave() {
        largar()
        eventos.estado("a trocar a chave com o relógio")
        Negociacao(contexto, dispositivo, conta,
            aoProgredir = { t -> handler.post { registar("Fossil: troca de chave: $t") } },
            aoTerminar = { nova ->
                handler.post {
                    if (nova != null) {
                        Negociacao.guardar(contexto, nova)
                        chave = nova
                        chaveTrocada = true
                        registar("Fossil: chave nova trocada com o relógio; a ligar de novo com ela")
                    } else {
                        registar("Fossil: a troca de chave não resultou; o relógio continua só com as notificações")
                    }
                    religar()
                }
            },
        ).iniciar()
    }

    /** Larga a ligação e cria outra, com um [Gatt] novo. */
    private fun religar() {
        largar()
        gatt = Gatt(contexto, dispositivo, handler, this).also { it.ligar() }
        eventos.estado("à procura do relógio")
    }

    /**
     * O arranque ([inicializar]) chegou à autenticação ([aposAutenticar]). Se um pedido dele falhar, a ligação fica sem
     * autenticar para sempre, com o fundo parado (os comandos do relógio continuam): aconteceu quando a Swatchy
     * reiniciou a meio de uma leitura de ficheiro e o relógio continuou a responder à anterior. Ao fim de
     * [ESPERA_ARRANQUE_MS] sem lá chegar, [arranquePreso] liga-se de novo.
     */
    private var arrancou = false

    private val arranquePreso = Runnable {
        if (arrancou) return@Runnable
        registar("arranque da ligação preso há ${ESPERA_ARRANQUE_MS / 1000} s: a ligar de novo")
        religar()
    }

    fun parar() {
        contexto.contentResolver.unregisterContentObserver(keyarchyMudou)
        handler.post {
            gatt?.fechar()
            gatt = null
            thread.quitSafely()
        }
    }

    // ---- fila ----

    private fun enfileirar(p: Pedido, prioridade: Boolean = false) {
        if (gatt?.pronto != true) return
        val a = atual
        if (a != null && !a.terminado) {
            if (prioridade) fila.addFirst(p) else fila.addLast(p)
            return
        }
        executar(p)
    }

    private fun executar(p: Pedido) {
        atual = p
        handler.removeCallbacks(expirou)
        handler.postDelayed(expirou, 60_000)
        when (p) {
            is PedidoMtu -> gatt?.pedirMtu(512)
            is Passo -> p.accao()
            else -> gatt?.escrever(p.uuid, p.dados(this))
        }
        if (p.terminado && atual === p) {
            atual = null
            handler.removeCallbacks(expirou)
            proximo()
        }
    }

    private fun proximo() {
        val p = fila.removeFirstOrNull() ?: return
        executar(p)
    }

    /** Desiste do pedido em curso se ainda for [p] (perguntas que esperam por um toque no relógio). */
    private fun desistirDepois(p: Pergunta, ms: Long) = handler.postDelayed({
        if (atual === p) {
            p.desistir()
            if (atual === p) { atual = null; handler.removeCallbacks(expirou); proximo() }
        }
    }, ms)

    /** Pedidos cifrados precisam de uma autenticação imediatamente antes (números novos para o IV). */
    private fun cifrado(p: Pedido) = enfileirar(VerificarChave { ok -> if (ok) enfileirar(p, prioridade = true) })

    private fun resposta(uuid: UUID, valor: ByteArray) {
        val p = atual
        if (p == null) { proximo(); return }
        val fim = try {
            p.resposta(this, uuid, valor)
            p.terminado
        } catch (e: Exception) {
            Log.w(TAG, "$p falhou: ${e.message}")
            registar("$p falhou: ${e.message}")
            p.falhou()
            true
        }
        if (fim && atual === p) {
            atual = null
            handler.removeCallbacks(expirou)
            proximo()
        }
    }

    // ---- Gatt.Ouvinte ----

    override fun ligado() {
        eventos.estado("ligado, a preparar")
        val g = gatt ?: return
        val n = AVISOS.count { g.tem(it) }
        Log.i(TAG, "ligado: a avisar $n características; tem firmware=${g.tem(FIRMWARE)} bateria=${g.tem(BATERIA)}")
        for (u in AVISOS) if (g.tem(u)) g.avisar(u)
        g.ler(FIRMWARE)
    }

    override fun desligado() {
        autenticado = false
        listaAberta = false
        fila.clear()
        atual = null
        musicaAtual = null
        handler.removeCallbacks(expirou)
        eventos.estado("desligado")
    }

    override fun lido(uuid: UUID, valor: ByteArray) {
        when (uuid) {
            BATERIA -> { defs.bateria = valor[0].toInt(); eventos.atualizado() }
            FIRMWARE -> {
                firmware = String(valor).trimEnd('\u0000')
                defs.firmware = firmware
                inicializar()
            }
        }
    }

    override fun mudou(uuid: UUID, valor: ByteArray) {
        when (uuid) {
            UUID_EVENTOS -> try { eventoDoRelogio(valor) } catch (e: Exception) { Log.w(TAG, "evento: ${e.message}") }
            UUID_BASICO, UUID_FICHEIROS, UUID_DADOS, UUID_AUTENTICACAO -> resposta(uuid, valor)
            VOZ_ESTADO -> voz.estado(valor)
            VOZ_DADOS -> voz.dados(valor)
        }
    }

    /**
     * O que a [Voz] tem a dizer, no ecrã da app de voz ([APP_VOZ]): partido nas linhas como o texto das notificações
     * ([EcraNotificacoes.cortarVoz]), com as linhas (x), se vão em letra grande (g) e se há um comando ou um ditado por
     * enviar (e: o botão do meio envia-o, [Voz.enviar]).
     */
    private fun responderVoz(texto: String, porEnviar: Boolean) {
        val ecra = EcraNotificacoes.cortarVoz(texto)
        enviarJson(JSONObject().put("push", JSONObject().put("set", JSONObject().put("$APP_VOZ._.config.resposta",
            JSONObject().put("g", ecra.grande).put("x", JSONArray(ecra.linhas)).put("e", porEnviar)))))
    }

    /** A resposta a uma opção da app do menu ([APP_MENU]): ela mostra [texto] e volta ao mostrador. */
    private fun responderMenu(texto: String) = enviarJson(JSONObject().put("push", JSONObject().put("set",
        JSONObject().put("$APP_MENU._.config.resposta", texto))))

    /** O menu ([APP_MENU]) abriu: recebe o estado do "não incomodar", para a opção dizer "Ligar" ou "Desligar". */
    private fun estadoAoMenu() = enviarJson(JSONObject().put("push", JSONObject().put("set",
        JSONObject().put("$APP_MENU._.config.nao_incomodar", naoIncomodar()))))

    /**
     * O menu abriu: a temperatura da caldeira, os banhos que faltam e se está a aquecer, lidos ao Home Assistant noutra
     * thread. Se ele não responder, a opção fica só "Caldeira".
     */
    private fun caldeiraAoMenu() = thread {
        val e = try {
            caldeira.estado()
        } catch (ex: Exception) {
            handler.post { registar("caldeira por ler: $ex") }
            return@thread
        }
        handler.post {
            enviarJson(JSONObject().put("push", JSONObject().put("set", JSONObject().put("$APP_MENU._.config.caldeira",
                JSONObject().put("temperatura", e.temperatura).put("banhos", e.banhos).put("a_aquecer", e.aAquecer)))))
        }
    }

    /** "Aquecer agora" no menu: liga-o no Home Assistant, noutra thread, e o menu mostra a resposta. */
    private fun aquecerCaldeira() = thread {
        val texto = try {
            caldeira.aquecer()
        } catch (e: Exception) {
            handler.post { registar("aquecer a caldeira falhou: $e") }
            "A caldeira não respondeu"
        }
        handler.post { responderMenu(texto) }
    }

    override fun mtu(mtu: Int) {
        this.mtu = mtu
        val p = atual
        if (p is PedidoMtu) {
            p.feito = true
            atual = null
            handler.removeCallbacks(expirou)
            proximo()
        }
    }

    override fun escritaFalhou(uuid: UUID) {
        Log.w(TAG, "escrita falhou em $uuid durante $atual")
        if (uuid == UUID_AUTENTICACAO) {
            fila.clear()
            eventos.estado("a autenticação falhou")
        }
        atual?.falhou()
        atual = null
        handler.removeCallbacks(expirou)
        proximo()
    }

    // ---- arranque ----

    private fun versaoFirmware(): Pair<Int, Int> {
        val m = Regex("(?<=[A-Z]{2}[0-9]\\.[0-9]\\.)([0-9]+)\\.([0-9]+)").find(firmware) ?: return 0 to 0
        return m.groupValues[1].toInt() to m.groupValues[2].toInt()
    }

    private fun pelaMenos(major: Int, minor: Int): Boolean {
        val (a, b) = versaoFirmware()
        return a > major || (a == major && b >= minor)
    }

    private fun versao(major: Int): Short = versoes[major] ?: 2

    private fun inicializar() {
        arrancou = false
        handler.removeCallbacks(arranquePreso)
        handler.postDelayed(arranquePreso, ESPERA_ARRANQUE_MS)
        fila.clear()
        atual = null
        autenticado = false
        vista = -1
        aInstalar = false
        falhasFundo = 0
        vibrar = false
        enfileirar(PedidoMtu())
        listarApps("ao ligar")
        enfileirar(LerFicheiro(Handles.DEVICE_INFO) { f ->
            versoes = lerVersoes(semCabecalho(f))
            eventos.estado("a autenticar")
            enfileirar(VerificarChave { ok -> aposAutenticar(ok) })
        })
    }

    private fun lerVersoes(dados: ByteArray): HashMap<Int, Short> {
        val v = HashMap<Int, Short>()
        val b = dados.le()
        while (b.remaining() > 0) {
            val tipo = b.getShort().toInt()
            val n = b.get().toInt() and 0xFF
            val conteudo = ByteArray(n).also { b.get(it) }
            if (tipo == 0x0a) {
                val c = conteudo.le()
                while (c.remaining() >= 3) v[c.get().toInt() and 0xFF] = c.getShort()
            }
        }
        v[0x13] = 2
        v[0x15] = 3
        return v
    }

    private fun aposAutenticar(ok: Boolean) {
        arrancou = true
        autenticado = ok
        chaveRecusada = !ok
        if (!ok) {
            eventos.estado("chave recusada pelo relógio")
            registar("Fossil: o relógio não aceitou a chave da Swatchy; só chegam as notificações (o fundo, as apps " +
                "e as definições ficam parados)")
            configurar(false)
            chaveDoServidor()
            return
        }
        if (chaveTrocada) registar("Fossil: o relógio aceitou a chave nova")
        else if (chaveDoServidorTentada) registar("Fossil: o relógio aceitou a chave do servidor da Fossil")
        chaveTrocada = false
        chaveDoServidorTentada = false
        if (!pelaMenos(2, 22)) { configurar(true); return }
        enfileirar(Pergunta(UUID_AUTENTICACAO, byteArrayOf(1, 7), byteArrayOf(3, 7), 3) { r ->
            if (r == 0.toByte()) {
                eventos.estado("confirma a ligação no relógio")
                registar("Fossil: o relógio pede para confirmares a ligação nele (30 s)")
                val p = Pergunta(UUID_AUTENTICACAO, byteArrayOf(2, 6, 0x30, 0x75, 0, 0, 0), byteArrayOf(3, 6, 0), 4) { c ->
                    val confirmado = c == 1.toByte()
                    registar(if (confirmado) "Fossil: ligação confirmada no relógio"
                        else "Fossil: ligação não confirmada no relógio; só chegam as notificações " +
                            "(\"Ligar de novo\" para repetir)")
                    if (confirmado) emparelhar()
                    configurar(confirmado)
                }
                enfileirar(p, prioridade = true)
                desistirDepois(p, 30_000)
            } else {
                configurar(true)
            }
        })
    }

    private fun emparelhar() {
        enfileirar(Pergunta(UUID_BASICO, byteArrayOf(1, 0x16), byteArrayOf(3, 0x16), 3) { r ->
            if (r != null && r != 1.toByte()) {
                enfileirar(Pergunta(UUID_BASICO, byteArrayOf(2, 0x16), byteArrayOf(3, 0x16), 3) {}, prioridade = true)
            }
        })
    }

    private fun configurar(comChave: Boolean) {
        configurarChamadas()
        if (comChave) {
            enviarConfiguracao(le(7).putShort(16).put(4).putInt(8).array()) // unidades métricas
            acertarHoraAgora()
            if (defs.alarmesDefinidos) enviarAlarmesAgora()
            sincronizarAgora()
        }
        enviarBotoesAgora()
        if (comChave) {
            // Chegou alguma notificação com o relógio fora de alcance: um toque quando o fundo estiver à vista, se ainda
            // houver uma pendente para mostrar.
            vibrar = avisoPerdido && !naoIncomodar() && !Nucleo.ouvinte?.lista.isNullOrEmpty()
            avisoPerdido = false
            copiarAppsPendentes(); removerAppsPendentes(); instalarWappPendente(); apagarAppsNaoUsadas(); instalarApps()
        }
        enfileirar(Passo { eventos.estado(if (comChave) "ligado" else "ligado sem chave: só notificações") })
    }

    // ---- configuração ----

    private fun enviarConfiguracao(itens: ByteArray) =
        cifrado(EnviarFicheiro(Handles.CONFIGURATION, comCabecalho(Handles.CONFIGURATION, 2, itens), cifrado = true))

    private fun acertarHoraAgora() {
        val agora = System.currentTimeMillis()
        val desvio = TimeZone.getDefault().getOffset(agora) / 60_000
        enviarConfiguracao(
            le(11).putShort(12).put(8)
                .putInt((agora / 1000).toInt()).putShort((agora % 1000).toShort()).putShort(desvio.toShort())
                .array()
        )
    }

    private fun lerConfiguracao() {
        cifrado(ProcurarFicheiro(0x08) { h ->
            if (h != null) enfileirar(LerFicheiro(h, cifrado = true) { f -> lerItens(semCabecalho(f)) }, prioridade = true)
        })
    }

    private fun lerItens(dados: ByteArray) {
        val b = dados.le()
        while (b.remaining() >= 3) {
            val id = b.getShort().toInt()
            val n = b.get().toInt() and 0xFF
            val c = ByteArray(n).also { b.get(it) }.le()
            when (id) {
                2 -> defs.passos = LocalDate.now().dayOfYear to c.getInt(0)
                0x0D -> defs.bateria = c.get(2).toInt()
            }
        }
        eventos.atualizado()
    }

    // ---- apps do relógio e botões ----

    /**
     * Lê a lista de apps do relógio. As que estavam na anterior e faltam sem a Swatchy as ter apagado vão para
     * o [registo], com o [motivo] da leitura ("ao ligar", "depois do envio n.º …").
     * [aoLer] recebe os nomes lidos, para confirmar um comando.
     */
    private fun listarApps(motivo: String, aoLer: (Set<String>) -> Unit = {}) {
        enfileirar(ProcurarFicheiro(0x15) { h ->
            if (h == null) registar("lista de apps $motivo: o relógio não a deu")
            else enfileirar(LerFicheiro(h) { f ->
                val apps = ArrayList<Pair<String, Int>>()    // nome e handle de cada entrada
                val b = f.le()
                b.position(12)
                while (b.remaining() > 4) {
                    b.getShort(); b.get()
                    val n = b.get() - 1
                    val nome = String(ByteArray(n).also { b.get(it) })
                    b.get()                                   // nulo
                    apps += nome to (b.get().toInt() and 0xFF)
                    b.getInt(); b.get(); b.get(); b.get(); b.get()
                }
                handlesApps.clear()
                handlesApps.putAll(apps.groupBy({ it.first }, { it.second }))
                val nomes = apps.map { it.first }
                val lista = apps.sortedBy { it.first }.joinToString(" ") { (nome, h) -> "$nome@%02x".format(h) }
                if (lista != ultimaLista) { registar("apps $motivo: $lista"); ultimaLista = lista }
                val faltam = defs.appsRelogio - nomes.toSet() - apagadas
                if (faltam.isNotEmpty()) registar("DESAPARECERAM $motivo: ${faltam.joinToString()}")
                esquecerFundosQueFaltam(nomes.toSet())
                defs.appsRelogio = nomes.sorted()
                eventos.atualizado()
                aoLer(nomes.toSet())
            }, prioridade = true)
        })
    }

    /**
     * Esquece o fundo dos mostradores da Swatchy que não estão nos [nomes] lidos do relógio (a app da Fossil apaga-os
     * ao pôr os dela), para o próximo fundo não os dar como já escritos ("reutilizado"). Se era o que estava à vista,
     * escreve já o fundo, que o relógio está a mostrar outra coisa.
     */
    private fun esquecerFundosQueFaltam(nomes: Set<String>) {
        var semVista = false
        Mostrador.nomes.forEachIndexed { i, nome ->
            if (nome in nomes || (fundos[i] == null && chaves[i] == null && vista != i)) return@forEachIndexed
            fundos[i] = null
            chaves[i] = null
            if (vista == i) { vista = -1; semVista = true }
            registar("$nome não está no relógio: fundo esquecido")
        }
        if (semVista) handler.post { if (autenticado) enviarFundo() }
    }

    /**
     * Apaga uma app do relógio (o ficheiro 0x15xx de cada cópia dela), volta a ler a lista e confirma no [registo] que
     * saiu. Antes de apagar, copia cada cópia para a pasta externa, como o relógio a dá (files/<nome>.wapp, ou
     * <nome>@<handle>.wapp quando há várias), para guardar as apps da Fossil que a app dela lá põe; a cópia que não se
     * conseguir ler fica no relógio. Um dos mostradores da Swatchy fica sem fundo conhecido, para o próximo fundo o
     * voltar a escrever.
     */
    private fun desinstalarApp(nome: String) {
        val handles = handlesApps[nome] ?: return registar("apagar $nome: não está na última lista lida do relógio")
        apagadas += nome
        Mostrador.nomes.indexOf(nome).takeIf { it >= 0 }?.let { fundos[it] = null; chaves[it] = null }
        registar("apagar " + handles.joinToString(" ") { "$nome@%02x".format(it) })
        for (h in handles) {
            val handle = ((0x15 shl 8) or h).toShort()
            val ficheiro = if (handles.size > 1) "$nome@%02x.wapp".format(h) else "$nome.wapp"
            enfileirar(LerFicheiro(handle) { w ->
                java.io.File(contexto.getExternalFilesDir(null), ficheiro).writeBytes(w)
                registar("copiada $nome@%02x para $ficheiro (%d bytes)".format(h, w.size))
                enfileirar(ApagarFicheiro(handle), prioridade = true)
            })
        }
        listarApps("depois de apagar $nome") { nomes ->
            registar(if (nome in nomes) "FALHOU: $nome continua no relógio" else "confirmado: $nome saiu do relógio")
        }
    }

    /**
     * Envia uma app ou um mostrador ([nome]) para o relógio, conta o envio ([Definicoes.enviosApps]) e escreve-o no
     * [registo], para se saber depois de que envio desapareceram apps.
     */
    private fun enviarApp(nome: String, wapp: ByteArray, aoTerminar: (Boolean) -> Unit) =
        enfileirar(EnviarFicheiro(Handles.APP_CODE, wapp, cifrado = false, aoTerminar = { ok ->
            val n = defs.enviosApps + 1
            defs.enviosApps = n
            ultimoEnvio = "envio n.º $n ($nome, ${if (ok) "ok" else "falhou"})"
            registar("$ultimoEnvio, ${wapp.size} bytes")
            if (ok) apagadas -= nome
            aoTerminar(ok)
        }))

    /** Escreve uma linha com a hora no [registo] e avisa o ecrã, que o mostra. */
    private fun registar(texto: String) {
        val f = registo ?: return
        runCatching { f.appendText("${LocalDateTime.now().format(HORA_REGISTO)} $texto\n") }
        eventos.atualizado()
    }

    /** Uma notificação que entrou ou saiu da lista do [Ouvinte], para o [registo]. */
    fun registarNotificacao(texto: String) = handler.post { registar(texto) }

    /**
     * Copia do relógio as apps listadas (uma por linha) num ficheiro "copiar" posto por adb na pasta externa: cada uma
     * fica em files/<nome>.wapp, o ficheiro 0x15xx da primeira cópia como o relógio o dá (com cabeçalho e CRC).
     */
    private fun copiarAppsPendentes() {
        val f = java.io.File(contexto.getExternalFilesDir(null), "copiar")
        if (!f.exists()) return
        for (nome in f.readLines().map { it.trim() }.filter { it.isNotEmpty() }) {
            val h = handlesApps[nome]?.first()
            if (h == null) { registar("copiar $nome: não está na última lista lida do relógio"); continue }
            enfileirar(LerFicheiro(((0x15 shl 8) or h).toShort()) { w ->
                java.io.File(contexto.getExternalFilesDir(null), "$nome.wapp").writeBytes(w)
                registar("copiada $nome@%02x (%d bytes)".format(h, w.size))
            })
        }
        f.delete()
    }

    /** Desinstala as apps listadas (uma por linha) num ficheiro "remover" posto por adb na pasta externa. */
    private fun removerAppsPendentes() {
        val f = java.io.File(contexto.getExternalFilesDir(null), "remover")
        if (!f.exists()) return
        f.readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { desinstalarApp(it) }
        f.delete()
    }

    /**
     * Os toques que levam app: o curto do meio, o longo do meio e o curto de baixo. O curto de cima não leva nada (é o de
     * sair, nas apps) e o longo de cima acende a luz ([Mostrador]).
     */
    fun eventosBotoes(): List<String> =
        listOf("middle_short_press_release", "middle_hold", "bottom_short_press_release")

    /** A app de cada botão ([eventosBotoes]), fixa ([PADRAO_BOTOES]): não se escolhe na app. */
    fun appsDosBotoes(): List<Pair<String, String>> =
        eventosBotoes().mapNotNull { evento -> PADRAO_BOTOES[evento]?.let { evento to it } }

    /** Se a [app] vai para os botões mesmo sem estar na lista de apps do relógio ([APPS_FORA_DA_LISTA]). */
    fun foraDaLista(app: String) = app in APPS_FORA_DA_LISTA

    /** Config completa dos botões ([appsDosBotoes]), só com as apps que o relógio tem. A Swatchy é a dona. */
    private fun enviarBotoesAgora() {
        val apps = defs.appsRelogio.toSet()
        val lista = JSONArray()
        for ((evento, app) in appsDosBotoes()) {
            if (app in apps || foraDaLista(app)) lista.put(JSONObject().put("button_evt", evento).put("name", app))
        }
        enviarJson(JSONObject().put("push", JSONObject().put("set", JSONObject().put("master._.config.buttons", lista))))
    }

    private fun enviarJson(o: JSONObject) {
        val handle = (0x0500 or (indiceJson++ and 0xFF)).toShort()
        enfileirar(EnviarFicheiro(handle, o.toString().toByteArray()))
    }

    // ---- notificações ----

    /** Os ícones e o filtro das chamadas: é com eles que o relógio mostra quem liga ([chamada]). */
    private fun configurarChamadas() {
        val icones = listOf(
            Imagens.icone(ICONE_CHAMADA, contexto.getDrawable(R.drawable.ic_phone_outline)!!),
            Imagens.icone(ICONE_PERDIDA, contexto.getDrawable(R.drawable.ic_phone_missed_outline)!!),
        )
        enfileirar(EnviarFicheiro(Handles.NOTIFICATION_IMAGES,
            comCabecalho(Handles.NOTIFICATION_IMAGES, versao(0x07), Imagens.ficheiro(icones))))
        enfileirar(EnviarFicheiro(Handles.NOTIFICATION_FILTER,
            comCabecalho(Handles.NOTIFICATION_FILTER, versao(0x0C), filtroChamadas())))
    }

    private fun filtroChamadas(): ByteArray {
        val corpo = java.io.ByteArrayOutputStream()
        fun icone(tipo: Int, nome: String) {
            corpo.write(tipo); corpo.write(0); corpo.write(nome.length + 1); corpo.write(nome.toByteArray()); corpo.write(0)
        }
        corpo.write(byteArrayOf(0x04, 4)); corpo.write(CRC_CHAMADA)
        corpo.write(byteArrayOf(0x80.toByte(), 1, 0, 0xC1.toByte(), 1, 0xFF.toByte()))
        corpo.write(byteArrayOf(0x82.toByte(), (ICONE_CHAMADA.length + 4).toByte()))
        icone(0x02, ICONE_CHAMADA); icone(0x40, ICONE_PERDIDA); icone(0xBD, ICONE_CHAMADA)
        val c = corpo.toByteArray()
        return le(c.size + 2).putShort(c.size.toShort()).put(c).array()
    }

    private fun ficheiroNotificacao(tipo: Int, flags: Int, titulo: String, remetente: String, mensagem: String, crc: Int, id: Int): ByteArray {
        val t = (titulo + "\u0000").toByteArray()
        val r = (remetente + "\u0000").toByteArray()
        val m = (mensagem.take(475) + "\u0000").toByteArray()
        val n = 10 + 4 + 4 + t.size + r.size + m.size
        return le(n).putShort(n.toShort()).put(10).put(tipo.toByte()).put(flags.toByte()).put(4).put(4)
            .put(t.size.toByte()).put(r.size.toByte()).put(m.size.toByte())
            .putInt(id).putInt(crc).put(t).put(r).put(m).array()
    }

    private fun tocarNotificacao(ficheiro: ByteArray) =
        enfileirar(EnviarFicheiro(Handles.NOTIFICATION_PLAY, comCabecalho(Handles.NOTIFICATION_PLAY, versao(0x09), ficheiro)))

    fun chamada(quem: String, aTocar: Boolean) = handler.post {
        gatt?.escrever(UUID_AUTENTICACAO, if (aTocar) VIBRAR else PARAR_VIBRAR)
        val crc = CRC_CHAMADA.le().getInt(0)
        tocarNotificacao(ficheiroNotificacao(if (aTocar) 1 else 7, if (aTocar) 0b00011000 else 0b10, "whatever", quem, "Chamada", crc, 1))
    }

    // ---- música ----

    fun musica(artista: String, album: String, titulo: String) = handler.post {
        val nova = Triple(artista, album, titulo)
        if (nova == musicaAtual) return@post
        musicaAtual = nova
        val t = titulo.toByteArray(); val ar = artista.toByteArray(); val al = album.toByteArray()
        val n = t.size + ar.size + al.size + 3 + 8
        val f = le(n).putShort(n.toShort()).put(1)
            .put((t.size + 1).toByte()).put((ar.size + 1).toByte()).put((al.size + 1).toByte())
            .put(0x0C).put(0).put(t).put(0).put(ar).put(0).put(al).put(0).array()
        enfileirar(EnviarFicheiro(Handles.MUSIC_INFO, comCabecalho(Handles.MUSIC_INFO, versao(0x04), f)))
    }

    fun musicaATocar(aTocar: Boolean) = handler.post {
        enfileirar(Escrita(UUID_EVENTOS, byteArrayOf(2, 5, if (aTocar) 0 else 1, 0)))
    }

    // ---- eventos do relógio ----

    private fun eventoDoRelogio(v: ByteArray) {
        when (v[1].toInt()) {
            0x05 -> if (v.size == 4) {
                val comando = v[3].toInt()
                registar("comando do relógio: música $comando")
                enfileirar(Escrita(UUID_EVENTOS, byteArrayOf(2, 5, v[3], 0)))
                eventos.musica(comando)
            }
            0x04 -> if (v.size > 7) when (v[7].toInt()) {
                0, 1 -> {
                    registar("comando do relógio: ${if (v[7].toInt() == 0) "atender" else "recusar"} a chamada")
                    chamada("", false)
                    eventos.chamada(atender = v[7].toInt() == 0)
                }
            }
            0x01 -> {
                val pedido = JSONObject(String(v, 3, v.size - 3)).getJSONObject("req")
                registar("comando do relógio: ${descreverPedido(pedido)}")
                when (pedido.optString("swatchy")) {
                    "lista" -> { listaAberta = true; enviarLista() }
                    "fechar" -> { listaAberta = false; handler.postDelayed(fundoAoFechar, ESPERA_FECHAR_MS) }
                    "tocar" -> eventos.tocarTelemovel(true)
                    "parar" -> eventos.tocarTelemovel(false)
                    "nao_incomodar" -> responderMenu(menu.trocarNaoIncomodar())
                    "menu" -> { estadoAoMenu(); caldeiraAoMenu() }
                    "aquecer" -> aquecerCaldeira()
                    "dispensar" -> dispensar(pedido.optInt("n"))
                    "responder" -> responder(pedido.optInt("n"))
                    "voz" -> abrirApp(APP_VOZ)
                    "telemovel" -> abrirApp(APP_TELEMOVEL)
                    "enviar" -> voz.enviar()
                    "fechar_voz" -> voz.fechada()
                    "botao" -> carregar(pedido.optInt("n"), pedido.optInt("i"))
                }
                if (pedido.has("master._.config.app_status")) {
                    enviarJson(JSONObject().put("res", JSONObject().put("id", pedido.getInt("id"))
                        .put("set", JSONObject().put("master._.config.app_status",
                            JSONObject().put("message", "").put("type", "success")))))
                }
            }
        }
    }

    /**
     * Para o registo: o pedido de uma app da Swatchy, com o número da notificação ("dispensar n.º 3"), ou, nos outros,
     * o que pedem ("master._.config.app_status").
     */
    private fun descreverPedido(pedido: JSONObject): String {
        val swatchy = pedido.optString("swatchy")
        if (swatchy.isEmpty()) return pedido.keys().asSequence().filter { it != "id" }.joinToString()
        return swatchy + if (pedido.has("n")) " n.º ${pedido.optInt("n")}" else ""
    }

    // ---- alarmes ----

    fun enviarAlarmes() = handler.post { enviarAlarmesAgora() }

    private fun enviarAlarmesAgora() {
        val alarmes = defs.alarmes.filter { it.ligado }
        val v = versao(0x0A)
        val dados = alarmes.map { a ->
            val repete = a.dias != 0
            byteArrayOf(
                if (repete) (0x80 or a.dias).toByte() else 0xFF.toByte(),
                (a.minuto or if (repete) 0x80 else 0).toByte(),
                a.hora.toByte(),
            )
        }
        val f = if (v.toInt() != 3) {
            dados.fold(ByteArray(0)) { acc, d -> acc + d }
        } else {
            alarmes.zip(dados).fold(ByteArray(0)) { acc, (a, d) ->
                val rotulo = a.titulo.ifEmpty { "---" }.take(15).toByteArray()
                val msg = "---".toByteArray()
                val n = 17 + rotulo.size + msg.size
                acc + le(n).put(0).putShort((n - 3).toShort()).put(0).putShort(3).put(d)
                    .put(1).putShort((rotulo.size + 1).toShort()).put(rotulo).put(0)
                    .put(2).putShort((msg.size + 1).toShort()).put(msg).put(0).array()
            }
        }
        enfileirar(EnviarFicheiro(Handles.ALARMS, comCabecalho(Handles.ALARMS, v, f)))
    }

    /** Instala um .wapp (app ou mostrador) posto por adb na pasta externa (files/app.wapp), e apaga-o. */
    private fun instalarWappPendente() {
        val f = java.io.File(contexto.getExternalFilesDir(null), "app.wapp")
        if (!f.exists()) return
        val bytes = f.readBytes()
        enviarApp(f.name, bytes) { ok ->
            if (ok) { f.delete(); handler.post { listarApps("depois do $ultimoEnvio") } }
            Log.i(TAG, if (ok) "app instalada" else "falha a instalar app")
        }
    }

    // ---- mostrador ----

    /** Mudou o "não incomodar" ou as notificações pendentes: envia o fundo novo, se mudar. */
    fun atualizarMostrador() = handler.post { if (autenticado) enviarFundo() }

    /** Chegou uma notificação que alerta: o relógio vibra quando o fundo dela estiver à vista (ou ao voltar a ligar). */
    fun avisar() = handler.post {
        if (!autenticado) { avisoPerdido = true; return@post }
        vibrar = true
        enviarFundo()
    }

    private var vibrar = false
    private var avisoPerdido = false              // chegou uma notificação que alerta com o relógio desligado

    /**
     * Vibra com o padrão de mensagem do relógio: o mostrador vibra quando recebe o menu ([Menu.estrutura]), e o fundo
     * não muda. O comando de vibrar das chamadas e do "encontrar" ([VIBRAR]) mostrava o ecrã de confirmar a ligação.
     */
    private fun vibrarSeFaltar() {
        if (!vibrar) return
        vibrar = false
        enviarJson(JSONObject().put("push", JSONObject().put("set",
            JSONObject().put("customWatchFace._.config.menu_structure", Menu.estrutura()))))
    }

    /**
     * O relógio guarda dois mostradores ([Mostrador.nomes]): o fundo de cada um ([Mostrador.fundo]), null se não se sabe
     * (a Swatchy arrancou ou o envio falhou), o mesmo fundo sem fugir aos ponteiros ([chaves]), que é o que se compara
     * para saber se mudou, e qual está à vista nesta ligação (-1 se não se sabe).
     */
    private val fundos = arrayOfNulls<Bitmap>(2)
    private val chaves = arrayOfNulls<Bitmap>(2)
    @Volatile private var vista = -1

    /** O fundo que a Swatchy pôs à vista no relógio, ou null se ainda não pôs nesta ligação (para a pré-visualização). */
    val fundoAVista: Bitmap? get() = vista.takeIf { it >= 0 }?.let { fundos[it] }
    private var aInstalar = false                 // um mostrador ou a app a caminho do relógio: o resto espera

    /**
     * Põe à vista o fundo do momento: branco com o telemóvel em "não incomodar" (qualquer filtro além de "tudo"), senão
     * preto, com os ícones e os nomes das notificações pendentes ([noFundo], até [Mostrador.MAXIMO_ICONES]), no
     * tom da idade de cada uma e fora dos ponteiros, e os eventos do Keyarchy ([eventosNoFundo]); volta aqui quando um
     * tom muda ([Mostrador.proximaMudanca]), quando um evento acaba, quando o seguinte entra nas 12 horas do mostrador
     * ([entradaDoEvento]) e à meia-noite. Só muda
     * quando muda o desenho sem fugir aos ponteiros ([chaves]): os ponteiros contam no desenho que vai, nunca para
     * reenviar (depois podem passar por cima dos ícones); o texto das notificações também não conta. Se o outro mostrador
     * já o tiver, basta selecioná-lo; senão reescreve o que não está à vista (o relógio mostra o último que recebe) e
     * seleciona-o. Cada seleção e cada erro a desenhar ficam no [registo]. A 4/12/2026 pareceu que o relógio ignorava a troca e deixava à vista a notificação
     * dispensada, mas era o fundo sem notificações que não se desenhava.
     * Com [refazer] escreve-o nos dois e no fim escolhe um e depois o outro.
     * Se o envio falhar, tenta de novo até conseguir, enquanto houver ligação (ao voltar a ligar o fundo segue na mesma),
     * com esperas que dobram a cada falha seguida ([esperaFundo]), para não gastar a bateria a reenviar; uma mudança
     * entretanto (notificação, não incomodar, tom) tenta logo. À [TENTATIVAS_FUNDO].ª falha a vibração deixa de esperar
     * pelo fundo.
     */
    private fun enviarFundo() {
        if (aInstalar) return
        handler.removeCallbacks(tentarFundo)
        val agora = System.currentTimeMillis()
        val naoIncomodar = naoIncomodar()
        val doKeyarchy = keyarchy.lista().orEmpty()
        val pendentes = noFundo(doKeyarchy)
        val eventos = eventosNoFundo(doKeyarchy, agora)
        handler.removeCallbacks(redesenhar)
        val mudanca = listOfNotNull(Mostrador.proximaMudanca(pendentes, agora), eventos.minOfOrNull { it.fim },
            entradaDoEvento(doKeyarchy, agora), meiaNoite(agora)).min()
        handler.postDelayed(redesenhar, mudanca - agora)
        val chave = try {
            Mostrador.fundo(
                contexto, pendentes, eventos, naoIncomodar, agora, defs.aoContrario, fugirAosPonteiros = false,
            )
        } catch (e: Exception) {
            Log.e(TAG, "erro a desenhar o fundo", e); registar("erro a desenhar o fundo: $e"); return
        }
        val alvo = if (refazer) {
            chaves.indexOfFirst { it?.sameAs(chave) != true }.takeIf { it >= 0 } ?: run {
                refazer = false
                mostrarFundo(1)
                aInstalar = true
                handler.postDelayed({ aInstalar = false; mostrarFundo(0); enviarFundo() }, PAUSA_FUNDO_MS)
                return
            }
        } else {
            if (vista >= 0 && chaves[vista]?.sameAs(chave) == true) { vibrarSeFaltar(); return }
            val guardado = chaves.indexOfFirst { it?.sameAs(chave) == true }
            if (guardado >= 0) {
                mostrarFundo(guardado, "reutilizado")
                vibrarSeFaltar()
                return
            }
            if (vista == 0) 1 else 0
        }
        val (fundo, wapp) = try {
            Mostrador.fundo(contexto, pendentes, eventos, naoIncomodar, agora, defs.aoContrario)
                .let { it to Mostrador.wapp(contexto, alvo, it, defs.aoContrario) }
        } catch (e: Exception) {
            Log.e(TAG, "erro a gerar o mostrador", e); registar("erro a gerar o mostrador: $e"); return
        }
        Log.i(TAG, "fundo novo: ${if (naoIncomodar) "branco" else "preto"} com ${pendentes.size} notificações" +
            if (eventos.isNotEmpty()) " e ${eventos.size} eventos" else "")
        aInstalar = true
        fundos[alvo] = null
        chaves[alvo] = null
        enviarApp(Mostrador.nomes[alvo], wapp) { ok ->
            listarApps("depois do $ultimoEnvio")
            handler.postDelayed({
                aInstalar = false
                when {
                    ok -> {   // se entretanto mudou, segue o novo
                        falhasFundo = 0
                        fundos[alvo] = fundo
                        chaves[alvo] = chave
                        if (!refazer) mostrarFundo(alvo)
                        enviarFundo()
                    }
                    autenticado -> {
                        falhasFundo++
                        Log.w(TAG, "falha a enviar o fundo ($falhasFundo seguidas)")
                        if (falhasFundo == TENTATIVAS_FUNDO) vibrarSeFaltar()
                        handler.postDelayed(tentarFundo, esperaFundo())
                    }
                }
            }, PAUSA_FUNDO_MS)
        }
    }

    /**
     * Escrever o fundo nos dois mostradores e escolher um e depois o outro: com a Swatchy acabada de arrancar ou depois
     * de "Sincronizar" ([refazerFundo]) não se sabe o que cada um tem nem qual está à vista, e o relógio parece não
     * redesenhar o que está à vista quando é reescrito e escolhido de novo (ficou o fundo antigo depois de atualizar).
     */
    private var refazer = true

    /**
     * "Sincronizar" no telemóvel, ou o modo ao contrário mudou: esquece o que se sabe dos mostradores e refaz o fundo
     * ([refazer]).
     */
    fun refazerFundo() = handler.post {
        fundos.fill(null)
        chaves.fill(null)
        vista = -1
        refazer = true
        if (autenticado) enviarFundo()
    }

    /** Envios do fundo falhados seguidos, nesta ligação. */
    private var falhasFundo = 0

    private val tentarFundo = Runnable { if (autenticado) enviarFundo() }

    /** A espera até tentar de novo o fundo: [PAUSA_FUNDO_MS] a dobrar a cada falha seguida, até [PAUSA_MAXIMA_FUNDO_MS]. */
    private fun esperaFundo() = minOf(PAUSA_FUNDO_MS shl minOf(falhasFundo - 1, 10), PAUSA_MAXIMA_FUNDO_MS)

    /**
     * A app das notificações fechou: o fundo que mudou com ela aberta (uma notificação dispensada lá) pode não ter
     * entrado, porque o relógio parece ignorar a troca de mostrador com uma app à frente. Volta a escolher o que está à
     * vista e envia o fundo se ainda faltar.
     */
    private val fundoAoFechar = Runnable {
        if (!autenticado || aInstalar) return@Runnable
        if (vista >= 0) mostrarFundo(vista, "de novo, ao fechar as notificações")
        enviarFundo()
    }

    /**
     * Uma notificação no fundo mudou de tom ([Mostrador.proximaMudanca]), o evento do fundo acabou ou passou a
     * meia-noite.
     */
    private val redesenhar = Runnable { if (autenticado) enviarFundo() }

    /**
     * As notificações do fundo, da mais recente para a mais antiga, até [Mostrador.MAXIMO_ICONES]: as que a Swatchy segue
     * ([Ouvinte.lista], as que alertam) e as que só a lista do Keyarchy ([doKeyarchy]) tem (as silenciosas e as
     * contínuas que ele mostra), com o ícone, o nome e a hora que ele dá. Estas nunca fazem vibrar.
     */
    private fun noFundo(doKeyarchy: List<Keyarchy.Entrada>): List<Ouvinte.Pendente> {
        val proprias = Nucleo.ouvinte?.lista.orEmpty()
        val chaves = proprias.map { it.chave }.toSet()
        val soDoKeyarchy = doKeyarchy.filterIsInstance<Keyarchy.Notificacao>().filter { it.chave !in chaves }.map {
            Ouvinte.Pendente(it.icone, it.nome, it.titulo, listOf(it.texto), it.chave, it.quando, false, it.dispensavel)
        }
        return (proprias + soDoKeyarchy).sortedByDescending { it.quando }.take(Mostrador.MAXIMO_ICONES)
    }

    /**
     * Os eventos do fundo, pela ordem do início: dos eventos com hora da lista do Keyarchy ([doKeyarchy]; os de hoje, sem
     * os afastados lá), os que estão a decorrer e os que começam antes de [JANELA_EVENTO_MS] (o mostrador só tem 12
     * horas: às 0h45, uma reunião às 14h ficava nas 2, como se fosse daqui a pouco; desde 14/12/2026, a pedido, só os
     * de menos de 10 horas); cada um fica até acabar. Os que começam perto uns dos outros arrumam-se no Mostrador.
     */
    private fun eventosNoFundo(doKeyarchy: List<Keyarchy.Entrada>, agora: Long) = comHora(doKeyarchy)
        .filter { it.fim > agora && it.inicio - agora < JANELA_EVENTO_MS }
        .sortedWith(compareBy({ it.inicio }, { it.fim }))

    /** Quando o próximo evento com hora ainda fora do mostrador ([eventosNoFundo]) entra nele, ou null se não houver. */
    private fun entradaDoEvento(doKeyarchy: List<Keyarchy.Entrada>, agora: Long) = comHora(doKeyarchy)
        .filter { it.inicio - agora >= JANELA_EVENTO_MS }.minOfOrNull { it.inicio - JANELA_EVENTO_MS }

    /** Os eventos com hora da lista do Keyarchy. */
    private fun comHora(doKeyarchy: List<Keyarchy.Entrada>) =
        doKeyarchy.filterIsInstance<Keyarchy.Evento>().filter { it.tipo == Keyarchy.Tipo.HORA }

    /** A meia-noite seguinte: os eventos do dia novo. */
    private fun meiaNoite(agora: Long) = java.util.Calendar.getInstance().apply {
        timeInMillis = agora
        add(java.util.Calendar.DAY_OF_MONTH, 1)
        set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** O telemóvel está em "não incomodar": qualquer filtro além de "tudo". */
    private fun naoIncomodar(): Boolean {
        val filtro = contexto.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        return filtro != NotificationManager.INTERRUPTION_FILTER_ALL && filtro != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    /** Pede ao relógio o mostrador [i] e escreve-o no [registo], com a [nota] que houver. */
    private fun mostrarFundo(i: Int, nota: String = "") {
        vista = i
        eventos.atualizado()
        registar("fundo à vista: ${Mostrador.nomes[i]}" + if (nota.isEmpty()) "" else ", $nota")
        enviarJson(JSONObject().put("push", JSONObject().put("set",
            JSONObject().put("themeApp._.config.selected_theme", Mostrador.nomes[i]))))
    }

    /**
     * Instala as [APPS_PROPRIAS], uma a uma (a cada ligação: são poucos KB, e assim o relógio fica sempre com a versão da
     * Swatchy), e põe-nas nos botões; volta a ler a lista para confirmar no [registo] que estão lá, e o fundo vai a
     * seguir (dois envios seguidos estragavam o segundo).
     */
    private fun instalarApps(i: Int = 0, tentativa: Int = 1) {
        val nome = APPS_PROPRIAS.getOrNull(i) ?: run {
            enviarBotoesAgora()
            listarApps("depois de instalar as apps da Swatchy") { nomes ->
                for (app in APPS_PROPRIAS) {
                    registar(if (app in nomes) "confirmado: $app está no relógio" else "FALHOU: $app não está no relógio")
                }
            }
            enviarFundo()
            return
        }
        val wapp = contexto.assets.open("fossil_hr/$nome.wapp").use { it.readBytes() }
        aInstalar = true
        enviarApp(nome, wapp) { ok ->
            handler.postDelayed({
                aInstalar = false
                when {
                    ok -> {
                        defs.appsRelogio = (defs.appsRelogio + nome).distinct().sorted()
                        eventos.atualizado()
                        instalarApps(i + 1)
                    }
                    tentativa < TENTATIVAS_FUNDO -> { Log.w(TAG, "falha a instalar a $nome (tentativa $tentativa)"); instalarApps(i, tentativa + 1) }
                    else -> { Log.w(TAG, "falha a instalar a $nome"); instalarApps(i + 1) }
                }
            }, PAUSA_FUNDO_MS)
        }
    }

    // ---- app das notificações ----

    /** A [APP_NOTIFICACOES] está aberta no relógio: recebe a lista de novo quando muda. */
    private var listaAberta = false

    /**
     * Os números que a app usa para cada entrada da lista, só das que lá estão: pela chave da notificação
     * ([Ouvinte.Pendente.chave]) ou, num evento, pela do Keyarchy depois de [EVENTO] ([chaveNaApp]).
     */
    private val numeros = HashMap<String, Int>()
    private var ultimoNumero = 0

    /** Os nomes dos botões que foram na última lista, pelo número da entrada: é por eles que a app os pede ([carregar]). */
    private val botoesEnviados = HashMap<Int, List<String>>()

    /**
     * Mudaram as notificações pendentes: pede já os resumos das que não cabem na app ([naApp]), para estarem prontos
     * quando ela abrir, e, com a app aberta, a lista vai de novo.
     */
    fun atualizarLista() = handler.post {
        Nucleo.ouvinte?.lista.orEmpty().take(MAXIMO_LISTA).forEach { naApp(it) }
        agendarLista()
    }

    /** Junta as mudanças seguidas (várias notificações que chegam juntas, um resumo que chega) num só envio. */
    private fun agendarLista() {
        if (!listaAberta) return
        handler.removeCallbacks(enviarListaAgendada)
        handler.postDelayed(enviarListaAgendada, ESPERA_LISTA_MS)
    }

    private val enviarListaAgendada = Runnable { if (listaAberta && autenticado) enviarLista() }

    /**
     * Envia para a app as entradas da lista ([entradas]), cada uma com o número, o título, o texto ([naApp]) e se vai em
     * letra grande (g), se tem resposta no telemóvel (r; só as que a Swatchy segue), os botões da notificação onde o
     * Keyarchy os mostra (a, cada um com as linhas da ação, l, e se vai em letra pequena, p) e se se pode dispensar (d;
     * os eventos podem).
     * As notificações que a Swatchy segue ([Ouvinte.lista]) vão com o que ela tirou delas; as outras (as silenciosas e
     * as contínuas) com o que o Keyarchy dá.
     */
    private fun enviarLista() {
        val pendentes = Nucleo.ouvinte?.lista.orEmpty().associateBy { it.chave }
        val entradas = entradas(pendentes)
        numeros.keys.retainAll(entradas.map(::chaveNaApp).toSet())
        botoesEnviados.clear()
        val lista = JSONArray()
        for (e in entradas) {
            val n = numeros.getOrPut(chaveNaApp(e)) { ++ultimoNumero }
            val k = e as? Keyarchy.Notificacao
            val p = k?.let { pendentes[it.chave] }
            val ecra = when {
                p != null -> naApp(p)
                k != null -> naApp(k.titulo, limpar(k.texto))
                else -> naApp(e as Keyarchy.Evento)
            }
            val botoes = k?.botoes.orEmpty()
            botoesEnviados[n] = botoes
            lista.put(JSONObject()
                .put("n", n)
                .put("t", ecra.titulo)
                .put("x", JSONArray(ecra.linhas))
                .put("g", ecra.grande)
                .put("r", p?.responde == true)
                .put("a", JSONArray(botoes.map { nome ->
                    EcraNotificacoes.botao(limpar(nome)).let { JSONObject().put("l", JSONArray(it.linhas)).put("p", it.pequeno) }
                }))
                .put("d", p?.dispensavel ?: k?.dispensavel ?: true))
        }
        Log.i(TAG, "lista da app: ${lista.length()} entradas")
        enviarJson(JSONObject().put("push", JSONObject().put("set",
            JSONObject().put("$APP_NOTIFICACOES._.config.lista", lista))))
    }

    /**
     * As entradas da app, no máximo [MAXIMO_LISTA]: as da lista do ecrã inicial do Keyarchy ([Keyarchy.lista]), pela
     * ordem dele, e depois as notificações [pendentes] que ele não mostra, da mais recente para a mais antiga. Sem o
     * Keyarchy, só as [pendentes].
     */
    private fun entradas(pendentes: Map<String, Ouvinte.Pendente>): List<Keyarchy.Entrada> {
        val doKeyarchy = keyarchy.lista().orEmpty().distinct()
        val mostradas = doKeyarchy.filterIsInstance<Keyarchy.Notificacao>().map { it.chave }.toSet()
        val resto = pendentes.values.filter { it.chave !in mostradas }
            .map { Keyarchy.Notificacao(it.chave, it.titulo, "", emptyList(), it.dispensavel, it.nome, it.icone, it.quando) }
        return (doKeyarchy + resto).take(MAXIMO_LISTA)
    }

    /** A chave de uma entrada em [numeros]: a da notificação, ou a do evento depois de [EVENTO]. */
    private fun chaveNaApp(e: Keyarchy.Entrada) = when (e) {
        is Keyarchy.Notificacao -> e.chave
        is Keyarchy.Evento -> EVENTO + e.chave
    }

    /**
     * O título e as linhas de um evento na app: no título a hora ("14:30–15:30"), "Dia inteiro" ou "Aniversário"; no
     * texto o nome e, numa linha nova, o que o Keyarchy mostra por baixo dele (o calendário, o dia). O que não cabe é
     * cortado.
     */
    private fun naApp(e: Keyarchy.Evento): EcraNotificacoes.NoEcra {
        val titulo = when (e.tipo) {
            Keyarchy.Tipo.HORA -> "${DateFormat.format("HH:mm", e.inicio)}–${DateFormat.format("HH:mm", e.fim)}"
            Keyarchy.Tipo.DIA -> "Dia inteiro"
            Keyarchy.Tipo.ANOS -> "Aniversário"
        }
        return EcraNotificacoes.cortar(titulo, listOf(e.titulo, e.detalhe).map(::limpar).filter { it.isNotEmpty() }
            .joinToString("\n"))
    }

    /** O título e as linhas do texto de [p] na app ([naApp]), com cada mensagem numa linha nova. */
    private fun naApp(p: Ouvinte.Pendente): EcraNotificacoes.NoEcra =
        naApp(p.titulo, p.mensagens.map(::limpar).filter { it.isNotEmpty() }.joinToString("\n"))

    /**
     * O [titulo] e as linhas do [texto] de uma notificação na app. O que não cabe no ecrã ([EcraNotificacoes]) vai
     * resumido ([Resumos]); enquanto o resumo não chega, ou se falhar, vai cortado, e o resumo segue quando chegar.
     */
    private fun naApp(titulo: String, texto: String): EcraNotificacoes.NoEcra {
        val t0 = limpar(titulo)
        val (t, x) = (if (EcraNotificacoes.cabe(t0, texto)) null else resumos.resumo(t0, texto)) ?: (t0 to texto)
        return EcraNotificacoes.cortar(t, x)
    }

    private fun limpar(s: String) = s.replace(Regex("\\s+"), " ").trim()

    /**
     * A app pediu para dispensar a entrada com o número [n]: uma notificação, no telemóvel (pela Swatchy, se ela a
     * segue, senão pelo Keyarchy), ou um evento, da lista do Keyarchy ([Keyarchy.dispensar]). A lista vai sempre de
     * novo: a app já a tirou, e se o telemóvel não a deixar dispensar ela volta.
     */
    private fun dispensar(n: Int) {
        val chave = numeros.entries.firstOrNull { it.value == n }?.key
        when {
            chave == null -> {}
            chave.startsWith(EVENTO) -> keyarchy.dispensar(chave.removePrefix(EVENTO))
            Nucleo.ouvinte?.lista.orEmpty().any { it.chave == chave } -> Nucleo.ouvinte?.dispensar(chave)
            else -> keyarchy.dispensarNotificacao(chave)
        }
        agendarLista()
    }

    /**
     * A app pediu para responder por voz à notificação com o número [n] e voltou ao mostrador: a fala seguinte é a
     * resposta ([Voz.responderA]), e o mostrador abre a app de voz ([abrirVoz]).
     */
    private fun responder(n: Int) {
        val chave = numeros.entries.firstOrNull { it.value == n }?.key ?: return
        val titulo = limpar(Nucleo.ouvinte?.lista?.firstOrNull { it.chave == chave }?.titulo ?: return)
        voz.responderA(chave, titulo)
        abrirApp(APP_VOZ)
        registar("resposta por voz pedida: $titulo")
    }

    /**
     * O mostrador abre a [app] (`start_app`, do mostrador do Gadgetbridge), porque o `open_app` de dentro de uma app não
     * abre nada: a app que a pede volta ao mostrador. A de voz ([APP_VOZ]) para "responder", ou "voz" em "Sem
     * notificações"; a de encontrar o telemóvel ([APP_TELEMOVEL]) no menu ("telemovel").
     */
    private fun abrirApp(app: String) = enviarJson(JSONObject().put("push", JSONObject().put("set",
        JSONObject().put("customWatchFace._.config.start_app", app))))

    /**
     * A app pediu para carregar no botão [i] da notificação com o número [n] (o "Fechar portão" do Home Assistant): o
     * Keyarchy carrega no que tem o nome que foi na lista ([botoesEnviados]); se entretanto a notificação mudou e já não
     * o tem, não carrega em nenhum. O que o botão mudar na notificação segue na lista.
     */
    private fun carregar(n: Int, i: Int) {
        val chave = numeros.entries.firstOrNull { it.value == n }?.key ?: return
        val botao = botoesEnviados[n]?.getOrNull(i) ?: return
        registar("botão ${if (keyarchy.carregar(chave, botao)) "carregado" else "por carregar"}: $botao")
    }

    /**
     * Apaga do relógio as apps que não se usam: tudo o que não é um dos mostradores ([Mostrador.nomes]), uma das
     * [APPS_PROPRIAS], a app de um botão ([appsDosBotoes]) ou uma das [APPS_MANTIDAS]. As [APPS_PROPRIAS] repetidas saem também, com todas as cópias: a instalação a seguir põe uma nova.
     */
    private fun apagarAppsNaoUsadas() {
        val usadas = Mostrador.nomes + APPS_PROPRIAS + appsDosBotoes().map { it.second } + APPS_MANTIDAS
        handlesApps.filter { (nome, handles) -> nome !in usadas || (nome in APPS_PROPRIAS && handles.size > 1) }
            .keys.forEach { desinstalarApp(it) }
    }

    // ---- atividade ----

    fun sincronizar() = handler.post { sincronizarAgora() }

    fun acertarHora() = handler.post { if (autenticado) acertarHoraAgora() }

    private fun sincronizarAgora() {
        if (!autenticado) return
        lerConfiguracao()
        enfileirar(ProcurarFicheiro(0x01) { h ->
            if (h == null) {
                defs.ultimaSincronizacao = System.currentTimeMillis()
                eventos.atualizado()
            } else {
                cifrado(LerFicheiro(h, cifrado = true) { f ->
                    try {
                        historico.juntar(Atividade.ler(f))
                        enfileirar(ApagarFicheiro(h))
                        defs.ultimaSincronizacao = System.currentTimeMillis()
                    } catch (e: Exception) {
                        Log.w(TAG, "atividade ilegível: ${e.message}")
                        File(contexto.filesDir, "atividade-${System.currentTimeMillis()}.bin").writeBytes(f)
                    }
                    eventos.atualizado()
                })
            }
        })
    }

    // ---- ponteiros e encontrar ----

    fun controlarPonteiros() = handler.post {
        enfileirar(Escrita(UUID_BASICO, byteArrayOf(2, 21, 1, 1, 0, 0)))
        val todos = le(5 + 15).put(2).put(0x15).put(3).put(2).put(3)
        for (p in 1..3) todos.put(p.toByte()).putShort(0).put(3).put(1)
        enfileirar(Escrita(UUID_BASICO, todos.array()))
    }

    /** [ponteiro]: 1 horas, 2 minutos, 3 mostrador pequeno. */
    fun moverPonteiro(ponteiro: Int, graus: Int) = handler.post {
        val b = le(10).put(2).put(0x15).put(3).put(1).put(1)
            .put(ponteiro.toByte()).putShort(Math.abs(graus).toShort()).put(if (graus >= 0) 1 else 2).put(1)
        enfileirar(Escrita(UUID_BASICO, b.array()))
    }

    /**
     * Reinicia o relógio: o comando que o Gadgetbridge manda depois de atualizar o firmware (OTAResetRequest,
     * 02 F1 0A). Não é a reposição de fábrica (02 F1 23). A ligação cai e o Gatt volta a ligar sozinho.
     */
    fun reiniciar() = handler.post { enfileirar(Escrita(UUID_BASICO, byteArrayOf(2, 0xF1.toByte(), 0x0A))) }

    /** Guarda a posição atual como 12:00, larga os ponteiros e volta a acertar a hora para os pôr na hora certa. */
    fun guardarPonteiros() = handler.post {
        enfileirar(Escrita(UUID_BASICO, byteArrayOf(2, 0xF2.toByte(), 0x0E)))
        enfileirar(Escrita(UUID_BASICO, byteArrayOf(2, 21, 2, 0, 0)))
        if (autenticado) acertarHoraAgora()
    }

    fun encontrar(ligar: Boolean) = handler.post {
        gatt?.escrever(UUID_AUTENTICACAO, if (ligar) VIBRAR else PARAR_VIBRAR)
        if (ligar && pelaMenos(2, 22)) {
            val p = Pergunta(UUID_AUTENTICACAO, byteArrayOf(2, 6, 0x30, 0x75, 0, 0, 0), byteArrayOf(3, 6, 0), 4) {}
            enfileirar(p)
            desistirDepois(p, 30_000)
        }
    }

    companion object {
        private const val TAG = "Swatchy"
        private const val TENTATIVAS_FUNDO = 3
        private val HORA_REGISTO = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private const val PAUSA_FUNDO_MS = 3000L
        private const val PAUSA_MAXIMA_FUNDO_MS = 10 * 60_000L
        /** Um evento só vai para o mostrador quando faltar menos do que isto para começar (o mostrador tem 12 h). */
        private const val JANELA_EVENTO_MS = 10 * 3_600_000L
        // No mostrador: meio = as notificações pendentes (sem nenhuma, a voz); meio longo = a app de voz; baixo = o menu
        // ("não incomodar", encontrar o telemóvel); cima longo = a luz. Dentro das apps da Swatchy (relogio/): cima =
        // voltar ao mostrador, cima longo = a luz, meio = escolher, baixo = seguinte; na de voz, meio = o mais comum
        // (parar de gravar, enviar, gravar outro) e baixo = repetir.
        const val APP_NOTIFICACOES = "notificacoesApp"
        private const val APP_TELEMOVEL = "telemovelApp"
        private const val APP_MENU = "menuSwatchyApp"
        private const val APP_VOZ = "vozSwatchyApp"
        /** As apps do relógio feitas para a Swatchy (relogio/ no repositório), nos assets. */
        private val APPS_PROPRIAS = listOf(APP_NOTIFICACOES, APP_TELEMOVEL, APP_MENU, APP_VOZ)
        /**
         * Apps da Fossil que ficam no relógio sem a Swatchy as usar, por precaução: o painel das notificações pode ser o
         * que mostra as chamadas, e as definições podem fazer falta ao firmware. A Alexa fica enquanto não se souber se a
         * app de voz ([APP_VOZ]) consegue ligar o microfone.
         */
        private val APPS_MANTIDAS = listOf("notificationsPanelApp", "settingApp", "AlexaApp")
        private const val MAXIMO_LISTA = 10
        private const val ESPERA_ARRANQUE_MS = 60_000L
        /** O começo da chave de um evento em [numeros], que nenhuma chave de notificação tem. */
        private const val EVENTO = "evento:"
        /**
         * Apps que vão para os botões mesmo sem virem na lista de apps do relógio: o treino não vem nela. As outras só
         * vão se estiverem lá: com uma app que não tem, o relógio parece recusar a lista inteira ("fecho recusado: 5",
         * 4/12/2026, com a Alexa fora do relógio).
         */
        private val APPS_FORA_DA_LISTA = setOf("workoutApp")
        private const val ESPERA_LISTA_MS = 1000L
        private const val ESPERA_FECHAR_MS = 1000L   // o relógio já ter saído da app quando o fundo é escolhido de novo
        private val PADRAO_BOTOES = mapOf(
            "middle_short_press_release" to APP_NOTIFICACOES,
            "middle_hold" to APP_VOZ,
            "bottom_short_press_release" to APP_MENU,
        )
        const val MUSICA_TOCAR_PAUSAR = 2
        const val MUSICA_SEGUINTE = 3
        const val MUSICA_ANTERIOR = 4
        const val MUSICA_MAIS_ALTO = 5
        const val MUSICA_MAIS_BAIXO = 6

        private val BATERIA: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        private val FIRMWARE: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        private val AVISOS = (2..7).map { UUID.fromString("3dda000$it-957f-7d4a-34a6-74696673696d") } + listOf(
            UUID.fromString("010541ae-efe8-11c0-91c0-105d1a1155f0"),
            UUID.fromString("fef9589f-9c21-4d19-9fc0-105d1a1155f0"),
            UUID.fromString("842d2791-0d20-4ce4-1ada-105d1a1155f0"),
        )
        private val VOZ_ESTADO: UUID = UUID.fromString("010541ae-efe8-11c0-91c0-105d1a1155f0")
        private val VOZ_DADOS: UUID = UUID.fromString("842d2791-0d20-4ce4-1ada-105d1a1155f0")
        private val VIBRAR = byteArrayOf(0x01, 0x04, 0x30, 0x75, 0x00, 0x00)
        private val PARAR_VIBRAR = byteArrayOf(0x02, 0x05, 0x04)
        private const val ICONE_CHAMADA = "icIncomingCall.icon"
        private const val ICONE_PERDIDA = "icMissedCall.icon"
        private val CRC_CHAMADA = byteArrayOf(0x80.toByte(), 0x00, 0x59, 0xB7.toByte())
    }
}
