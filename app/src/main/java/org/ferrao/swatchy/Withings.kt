package org.ferrao.swatchy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Um relógio Withings (o ScanWatch 2, e o ScanWatch e o Light) sem a app da Withings, só para notificações. Protocolo
 * transcrito do Gadgetbridge (service/devices/withingssteelhr, codeberg.org/Freeyourgadget/Gadgetbridge, AGPL-3.0):
 * - as mensagens Withings ([mensagem]: `01 | tipo | comprimento | blocos`, cada bloco `tipo | comprimento | dados`,
 *   tudo big-endian) vão pela característica de [ESCRITAS] e as respostas chegam por avisos nela, uma conversa de
 *   cada vez ([pedir]); as que o relógio inicia ([pedidoDoRelogio]) trazem os bits 0xC000 no tipo;
 * - as notificações vão por uma imitação do ANCS do iPhone: o telemóvel publica o serviço [ANCS] ([servidor]), o
 *   relógio subscreve-o, recebe "há uma notificação" na [FONTE] e pede o título e o texto pelo [CONTROLO], que seguem
 *   pelos [DADOS]; os ícones e as letras que lhe faltam pede-os por mensagens Withings ([icone], [glifos]).
 * Instala-se o relógio como a app da Withings o faz: na primeira ligação depois de emparelhado, acertam-se os ponteiros
 * e ele sai do ecrã de instalação ([calibrar]); na seguinte, configura-se, com um segredo da Swatchy que ele passa a
 * pedir em cada ligação ([configurar], [desafio]); nas outras, apresenta-se ([apresentar]) e sincroniza o mínimo
 * ([sincronizar]). Cada notificação fica no registo como entregue quando o relógio
 * pede o texto dela ([pedidoDeAtributos]); se não a pedir em [ESPERA_PEDIDO_MS], a ligação está presa e liga-se de novo
 * ([verificar]), e as que faltam são reenviadas.
 */
@SuppressLint("MissingPermission")
class Withings(
    private val contexto: Context,
    private val dispositivo: BluetoothDevice,
    private val defs: Definicoes,
    private val eventos: Relogio.Eventos,
) : Gatt.Ouvinte {
    private val thread = HandlerThread("withings").apply { start() }

    /** O estado da ligação e a bateria (%, -1 por saber), à parte dos do Fossil, para a linha do Withings no ecrã. */
    @Volatile var estado = "parado"
        private set
    @Volatile var bateria = -1
        private set

    private fun estado(texto: String) {
        estado = texto
        eventos.atualizado()
    }
    private val handler = Handler(thread.looper)
    private var gatt: Gatt? = null
    private var escrita: UUID? = null
    private var mtu = 23
    /** Conta as ligações, para o que espera ([calibracao]) não seguir numa ligação nova. */
    private var ligacoes = 0

    private class Bloco(val tipo: Int, val dados: ByteArray)
    private class Recebida(val tipo: Int, val doRelogio: Boolean, val blocos: List<Bloco>) {
        fun bloco(tipo: Int) = blocos.firstOrNull { it.tipo == tipo }
    }
    /** Um pedido na fila; sem [esperar], segue o seguinte logo a seguir (as partes da lista de treinos). */
    private class Pedido(val tipo: Int, val bytes: ByteArray, val esperar: Boolean, val aoResponder: (Recebida) -> Unit)

    private val fila = ArrayDeque<Pedido>()
    private var atual: Pedido? = null
    private var aMontar: ByteArrayOutputStream? = null
    private var protocoloPronto = false

    private val semResposta = Runnable {
        registar("Withings: sem resposta à mensagem 0x%04x em %d s: a ligar de novo".format(
            atual?.tipo ?: 0, ESPERA_RESPOSTA_MS / 1000))
        religar()
    }

    // ---- ANCS ----

    private var servidor: BluetoothGattServer? = null
    private var fonte: BluetoothGattCharacteristic? = null
    private var dados: BluetoothGattCharacteristic? = null
    private var aoAdicionarServico: (() -> Unit)? = null
    private var subscreveuFonte = false
    private var subscreveuDados = false
    /** Ativar as notificações quando o relógio subscrever as duas características, uma vez por ligação. */
    private var ativarAncs = true
    private var ancsAtivo = false
    private val paraOServidor = ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>()
    private var aEnviarAoServidor = false
    private var ultimaRecuperacao = 0L

    private val servidorPreso = Runnable {
        registar("Withings: aviso ANCS sem confirmação em ${ESPERA_PEDIDO_MS / 1000} s: a ligar de novo")
        religar()
    }

    /** Uma notificação enviada ao relógio: a [fase] diz o que ele já pediu (0 nada, 1 a app, 2 o texto). */
    private class Aviso(
        val chave: String, val uid: Int, val app: String, val nome: String, val texto: String,
        val icone: android.graphics.drawable.Icon?,
        /** O primeiro nome e a última mensagem, para a lista de treinos ([treinos]). */
        val primeiro: String = nome, val resumo: String = texto,
        /** A hora da notificação, para a ordem dos que se carregam ao arrancar ([carregarPendentes]). */
        val quando: Long = System.currentTimeMillis(),
        /** A categoria ANCS: 0, outra; [CATEGORIA_CHAMADA] na chamada a fingir de [encontrar]. */
        val categoria: Int = 0,
    ) {
        var fase = 0
        var enviadoEm = 0L
        var naoMostradaRegistada = false
    }

    /** As notificações pendentes, pela chave (a do [Ouvinte.Pendente]). */
    private val avisos = LinkedHashMap<String, Aviso>()
    private var proximoUid = 1
    private val ordensDoRelogio = HashSet<Int>()
    /** A chave da notificação que está na lista de treinos do relógio ("" sem nenhuma), por ligação. */
    private var treinosEnviados: List<List<String>>? = null
    /** A chave da notificação de cada entrada da lista de treinos, pelo código do desporto. */
    private var entradasTreino = emptyMap<Int, String>()
    /** O objetivo de passos que o relógio tem ([ponteiroDosPassos]), por ligação. */
    private var objetivoEnviado: Int? = null
    private val caldeira = Caldeira(defs)
    /** A última temperatura da caldeira lida ([lerCaldeiraECasa]); null antes da primeira. */
    private var temperaturaCaldeira: Int? = null
    /** Se estás em casa, pela pessoa das Definições ([lerCaldeiraECasa]); sem pessoa, sempre. */
    private var emCasa = false
    /** Os ecrãs personalizados que o relógio tem na lista ([atualizarEcras]), por ligação. */
    private var listaEnviada: List<Int>? = null
    /** As linhas de cada ecrã personalizado que o relógio tem ([atualizarEcras]), por ligação. */
    private var conteudoEnviado: Map<Int, Pair<String, String>>? = null
    /** A chamada a fingir de [encontrar], enquanto está no relógio. */
    private var chamada: Aviso? = null
    /** Se as notificações já pendentes ao arrancar já foram carregadas ([carregarPendentes]). */
    private var pendentesCarregados = false
    /** A hora de início do último treino que o relógio começou ([treinoComecou]). */
    private var ultimoTreino: List<Byte>? = null

    // ---- ligação ----

    fun iniciar() = handler.post {
        if (dispositivo.bondState != BluetoothDevice.BOND_BONDED) {
            registar("Withings: o relógio não está emparelhado: emparelha-o nas definições Bluetooth (com o PIN dele)")
        }
        ligar()
    }

    fun parar() = handler.post {
        largar()
        thread.quitSafely()
    }

    /** O Bluetooth do telemóvel desligou-se ou voltou, como em [Relogio.bluetooth]. */
    fun bluetooth(ligado: Boolean) = handler.post {
        largar()
        if (ligado) ligar() else estado("Bluetooth desligado")
    }

    fun acertarHora() = handler.post { if (protocoloPronto) pedir(SET_TIME, listOf(hora())) }

    /** Ligado e sincronizado: pronto para a calibração dos ponteiros, a pedido. */
    val pronto get() = protocoloPronto

    /** A calibração a pedido (as Definições): os ponteiros vão para as 12:00 até [guardarPonteiros]. */
    fun calibrarPonteiros() = handler.post { if (protocoloPronto) pedir(START_HANDS_CALIBRATION) }

    /**
     * Roda o [ponteiro] (0 minutos, 1 horas, 2 passos, como no Gadgetbridge) [passos] passos do motor. Vai fora da fila
     * das conversas, como no Gadgetbridge: a resposta, se vier, não se espera.
     */
    fun moverPonteiro(ponteiro: Int, passos: Int) = handler.post {
        if (!protocoloPronto) return@post
        val dados = ByteBuffer.allocate(3).put(ponteiro.toByte()).putShort(passos.toShort()).array()
        enviar(mensagem(MOVE_HAND, listOf(bloco(B_MOVE_HAND, dados))))
    }

    /**
     * A sequência da app da Withings depois da calibração, a pedido (as Definições): do 0x097d e do SET_TIME ao
     * SETUP_FINISHED e ao SYNC_OK ([instalar]), com o segredo que o relógio já tem.
     */
    fun repetirInstalacao() = handler.post {
        if (!protocoloPronto) return@post
        registar("Withings: a repetir a instalação, a pedido")
        instalar(defs.withingsSegredo ?: novoSegredo().also { defs.withingsSegredo = it })
    }

    /**
     * Uma notificação de teste, a pedido (as Definições), pelo mesmo caminho das outras: o registo diz quando o relógio
     * a pede ([pedidoDeAtributos]). Fica até à seguinte, fora da lista do [Ouvinte] ([lista]).
     */
    fun notificacaoDeTeste() = handler.post {
        val hora = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        avisos.remove(chaveDeTeste)?.let { if (ancsAtivo) notificarServidor(fonte, fonteAncs(EVENTO_REMOVIDA, it.uid)) }
        val a = Aviso(chaveDeTeste, proximoUid++, contexto.packageName, "Swatchy", "Notificação de teste das $hora",
            Icon.createWithResource(contexto, R.drawable.ic_watch))
        avisos[chaveDeTeste] = a
        if (ancsAtivo) {
            registar("Withings: notificação de teste das $hora enviada")
            enviarAdicionado(a)
        } else {
            registar("Withings: notificação de teste das $hora à espera de que o relógio subscreva as notificações")
        }
        if (protocoloPronto) treinos()
        ponteiroDosPassos()
    }

    /**
     * Procurar o relógio, a pedido (cartão do Withings): uma chamada a fingir de "Swatchy" ([APP_CHAMADA]), fora da
     * lista das notificações, e ao mesmo tempo a vibração direta
     * (VIBRAR, do dicionário da app da Withings; experiência). A chamada sai ao fim de [DURACAO_ENCONTRAR_MS] ou ao
     * tocar outra vez.
     */
    fun encontrar() = handler.post {
        if (chamada != null) {
            terminarChamada()
            registar("Withings: encontrar o relógio: parado")
            return@post
        }
        if (!protocoloPronto) {
            registar("Withings: encontrar o relógio: sem ligação")
            return@post
        }
        val c = Aviso(CHAVE_CHAMADA, proximoUid++, APP_CHAMADA, "Swatchy", "",
            Icon.createWithResource(contexto, R.drawable.ic_phone_outline), categoria = CATEGORIA_CHAMADA)
        chamada = c
        if (ancsAtivo) enviarAdicionado(c)
        registar("Withings: encontrar o relógio: chamada" + (if (ancsAtivo) "" else " por enviar (sem ANCS)") +
            " e vibração")
        vibrar.run()
        handler.postDelayed(fimDaChamada, DURACAO_ENCONTRAR_MS)
    }

    /**
     * A vibração direta de [encontrar], repetida de [INTERVALO_VIBRAR_MS] em [INTERVALO_VIBRAR_MS] enquanto a chamada
     * está no relógio: uma ordem só (5 vezes 1 s) vibrava pouco.
     */
    private val vibrar: Runnable = object : Runnable {
        override fun run() {
            if (chamada == null || gatt == null) return
            pedir(VIBRAR, listOf(bloco(B_VIBRAR, ByteBuffer.allocate(5).putShort(VIBRAR_LIGADO_MS)
                .putShort(VIBRAR_DESLIGADO_MS).put(VIBRAR_VEZES).array())), fim = true) { r ->
                if (r.tipo == TRANSFER_COMPLETE) registar("Withings: vibração direta recusada")
            }
            handler.postDelayed(this, INTERVALO_VIBRAR_MS)
        }
    }

    private val fimDaChamada = Runnable { terminarChamada() }

    private fun terminarChamada() {
        handler.removeCallbacks(fimDaChamada)
        handler.removeCallbacks(vibrar)
        val c = chamada ?: return
        chamada = null
        if (ancsAtivo) notificarServidor(fonte, fonteAncs(EVENTO_REMOVIDA, c.uid))
    }

    /** A chave da notificação de teste, no formato das do Android ([appDe]). */
    private val chaveDeTeste get() = "0|${contexto.packageName}|teste|null|0"

    /** Guarda as posições como 12:00 e os ponteiros voltam à hora. */
    fun guardarPonteiros() = handler.post { if (protocoloPronto) pedir(STOP_HANDS_CALIBRATION) }

    /** O serviço ANCS primeiro (o relógio só o vê se já lá estiver quando liga), depois a ligação ao relógio. */
    private fun ligar() {
        abrirServidor {
            gatt = Gatt(contexto, dispositivo, handler, this).also { it.ligar() }
            estado("à procura do relógio")
        }
    }

    private fun largar() {
        handler.removeCallbacks(semResposta)
        handler.removeCallbacks(servidorPreso)
        gatt?.fechar()
        gatt = null
        servidor?.clearServices()
        servidor?.close()
        servidor = null
        desligado()
    }

    private fun religar() {
        largar()
        handler.removeCallbacks(ligarDeNovo)
        handler.postDelayed(ligarDeNovo, PAUSA_RELIGAR_MS)
    }

    private val ligarDeNovo = Runnable { ligar() }

    override fun ligado() {
        val g = gatt ?: return
        ligacoes++
        escrita = ESCRITAS.firstOrNull { g.tem(it) }
        if (escrita == null) {
            registar("Withings: o relógio não tem nenhuma das características conhecidas")
            return
        }
        estado("ligado, a preparar")
        // Como o Gadgetbridge: 2 s depois de ligar, os avisos e o MTU; o resto segue no [mtu].
        handler.postDelayed({
            gatt?.avisar(escrita!!)
            gatt?.pedirMtu(512)
        }, PAUSA_ARRANQUE_MS)
    }

    override fun desligado() {
        handler.removeCallbacks(semResposta)
        treinosEnviados = null
        objetivoEnviado = null
        handler.removeCallbacks(lerPassos)
        fila.clear()
        atual = null
        aMontar = null
        protocoloPronto = false
        ancsAtivo = false
        subscreveuFonte = false
        subscreveuDados = false
        ativarAncs = true
        paraOServidor.clear()
        aEnviarAoServidor = false
        estado("desligado")
    }

    override fun lido(uuid: UUID, valor: ByteArray) {}

    override fun escritaFalhou(uuid: UUID) {
        registar("Withings: escrita recusada em $uuid")
    }

    override fun mtu(mtu: Int) {
        this.mtu = mtu
        val endereco = dispositivo.address
        when {
            defs.withingsCalibrado != endereco -> calibrar()
            defs.withingsConfigurado != endereco -> configurar()
            else -> apresentar()
        }
    }

    // ---- arranque ----

    /**
     * A primeira fase da instalação, com as mensagens da app da Withings (registo HCI de 13/12/2026, mensagens 4 a 10):
     * a calibração e o [SAIR_DA_INSTALACAO], com que o relógio sai do ecrã de instalação (o ícone Bluetooth) e se
     * desliga. A instalação segue na ligação seguinte ([configurar]).
     */
    private fun calibrar() {
        registar("Withings: a acertar os ponteiros")
        probe {
            pedir(INITIAL_CONNECT)
            pedir(DESCONHECIDA_09C1)
            autenticarRelogio()
            pedir(SET_TIME, listOf(hora()))
            calibracao {
                pedir(SAIR_DA_INSTALACAO) {
                    defs.withingsCalibrado = dispositivo.address
                    defs.withingsConfigurado = null
                    registar("Withings: ponteiros acertados; a instalação segue quando o relógio voltar")
                    religar()
                }
            }
        }
    }

    /**
     * A segunda fase da instalação, com as mensagens da app da Withings (14 a 56) e um segredo novo ([SET_SECRET]) nas
     * [Definicoes], gerado depois do PROBE (que pode pedir o anterior). Ficam de fora a leitura dos dados de atividade
     * (0x0117/0x0118) e os passos que ela escreve no relógio (0x0961); o utilizador vai com valores neutros.
     */
    private fun configurar() {
        registar("Withings: a instalar o relógio")
        probe {
            val segredo = novoSegredo().also { defs.withingsSegredo = it }
            pedir(INITIAL_CONNECT)
            pedir(DESCONHECIDA_09C1)
            autenticarRelogio()
            pedir(SET_TIME, listOf(hora()))
            calibracao { instalar(segredo) }
        }
    }

    private fun instalar(segredo: String) {
        pedir(DESCONHECIDA_097D)
        pedir(GET_TRACKER_WEAR_POS)
        pedir(SET_TIME, listOf(hora()))
        pedir(SET_USER_UNIT, listOf(unidade(UNIDADE_RELOGIO, H24)))
        val s = texto(segredo)
        pedir(SET_SECRET, listOf(bloco(B_SECRET_USER, ByteBuffer.allocate(4 + s.size).putInt(ID_UTILIZADOR).put(s)
            .array()), bloco(B_SECRET, s)))
        pedir(SET_USER, listOf(utilizador()))
        pedir(SET_ACTIVITY_TARGET, listOf(bloco(B_ACTIVITY_TARGET, inteiros(0, OBJETIVO_PASSOS))))
        pedir(SET_USER_UNIT, listOf(unidade(UNIDADE_DISTANCIA, KM)))
        pedir(GET_ALARM_SETTINGS)
        pedir(GET_ALARM)
        pedir(GET_ALARM_ENABLED)
        pedir(GET_LOCALE)
        pedir(DESCONHECIDA_09AD)
        pedir(GET_WORKOUT_SCREEN_LIST)
        pedir(SET_WORKOUT_SCREEN, fim = true)
        pedir(DESCONHECIDA_014E, listOf(bloco(B_DESCONHECIDO_0217, inteiros(0))))
        pedir(SET_USER_UNIT, listOf(unidade(UNIDADE_PESO, KG)))
        pedir(GET_SCREEN_SETTINGS)
        listaEnviada = null
        atualizarEcras(forcar = true)
        pedir(GLANCE_GET)
        pedir(DESCONHECIDA_0996)
        semLembreteDeAtividade()
        pedir(SET_HR_ALERT_THRESHOLDS, listOf(bloco(B_FEATURE_TAGS_USER_ID, inteiros(ID_UTILIZADOR)),
            bloco(B_HR_ALERT_THRESHOLD, hex("000201000000002c")), bloco(B_HR_ALERT_THRESHOLD, hex("000101000000006e"))),
            fim = true)
        pedir(LER_PASSOS, listOf(bloco(B_LER_PASSOS, byteArrayOf(4))))
        pedir(GET_BATTERY) { bateria(it) }
        pedir(SETUP_FINISHED)
        pedir(DEPOIS_DA_INSTALACAO)
        pedir(SET_TRACKER_WEAR_POS, listOf(bloco(B_TRACKER_WEAR_POS, byteArrayOf(PULSO))))
        pedir(SYNC_OK) {
            defs.withingsConfigurado = dispositivo.address
            protocoloPronto = true
            estado("ligado")
            registar("Withings: relógio instalado; a ativar as notificações")
            // na primeira vez, o relógio só vê o serviço ANCS depois de voltar a ligar
            ativarNotificacoes { handler.postDelayed({ religar() }, PAUSA_ARRANQUE_MS) }
        }
    }

    /**
     * A calibração com as pausas da app da Withings: os ponteiros vão para a vertical e, passados [PAUSA_VERTICAL_MS]
     * (a app pergunta se estão), voltam à hora; [depois] segue passados [PAUSA_HORA_MS] (pergunta se a dão). Se a
     * ligação cair entretanto, não segue.
     */
    private fun calibracao(depois: () -> Unit) {
        val ligacao = ligacoes
        fun mesmaLigacao() = ligacao == ligacoes && gatt != null
        pedir(START_HANDS_CALIBRATION) {
            handler.postDelayed({
                if (mesmaLigacao()) pedir(STOP_HANDS_CALIBRATION) {
                    handler.postDelayed({ if (mesmaLigacao()) depois() }, PAUSA_HORA_MS)
                }
            }, PAUSA_VERTICAL_MS)
        }
    }

    /** As ligações seguintes: o relógio responde ao PROBE (pedindo o segredo) e segue a sincronização mínima. */
    private fun apresentar() = probe { sincronizar() }

    /**
     * Como a app da Withings depois do INITIAL_CONNECT: 32 bytes ao acaso, que o relógio devolve com uma assinatura (a
     * app confere assim que o relógio é da Withings; aqui não se confere).
     */
    private fun autenticarRelogio() {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        pedir(AUTENTICAR_RELOGIO, listOf(bloco(B_AUTENTICACAO, byteArrayOf(bytes.size.toByte()) + bytes)))
    }

    /** O PROBE; o relógio instalado pela Swatchy responde-lhe só depois do [desafio]. */
    private fun probe(depois: () -> Unit) {
        val probe = ByteBuffer.allocate(6).put(1).put(1).putInt(VERSAO_APP).array()
        val versao = ByteBuffer.allocate(2).putShort(Build.VERSION.SDK_INT.toShort()).array()
        pedir(PROBE, listOf(bloco(B_PROBE, probe), bloco(B_PROBE_OS_VERSION, versao))) { depois() }
    }

    /**
     * O relógio pede o segredo antes de responder ao PROBE: o bloco traz o MAC dele em texto e 16 bytes, e a resposta é
     * SHA1(bytes + MAC + segredo). Vai com um desafio nosso, como na app e no Gadgetbridge (a resposta do relógio não
     * se confere). Sem o segredo, não há resposta possível: larga-o, sem voltar a ligar.
     */
    private fun desafio(r: Recebida) {
        val c = r.bloco(B_CHALLENGE)?.dados ?: return
        val segredo = defs.withingsSegredo
        if (segredo == null) {
            registar("Withings: o relógio pede um segredo que a Swatchy não tem (instalado por outra app, ou " +
                "esquecido): faz o reset de fábrica do relógio e emparelha-o de novo na Swatchy")
            largar()
            estado("pede um segredo que a Swatchy não tem")
            return
        }
        val nMac = c[0].toInt() and 0xFF
        val mac = c.copyOfRange(1, 1 + nMac)
        val bytes = c.copyOfRange(2 + nMac, 2 + nMac + (c[1 + nMac].toInt() and 0xFF))
        val resposta = MessageDigest.getInstance("SHA-1").digest(bytes + mac + segredo.toByteArray())
        val nosso = ByteArray(16).also { SecureRandom().nextBytes(it) }
        enviar(mensagem(CHALLENGE, listOf(
            bloco(B_CHALLENGE_RESPONSE, byteArrayOf(resposta.size.toByte()) + resposta),
            bloco(B_CHALLENGE, byteArrayOf(nMac.toByte()) + mac + byteArrayOf(nosso.size.toByte()) + nosso),
        )))
    }

    /**
     * A sincronização completa do Gadgetbridge sem a atividade: o utilizador, o objetivo e as unidades, e o SYNC_OK a
     * fechar (sem ele, deixa de responder).
     */
    private fun sincronizar() {
        carregarPendentes()
        pedir(INITIAL_CONNECT)
        pedir(GET_ANCS_STATUS)
        pedir(GET_BATTERY) { bateria(it) }
        pedir(SET_TIME, listOf(hora()))
        pedir(SET_USER, listOf(utilizador()))
        pedir(SET_USER_UNIT, listOf(unidade(UNIDADE_DISTANCIA, KM)))
        pedir(SET_USER_UNIT, listOf(unidade(UNIDADE_RELOGIO, H24)))
        semLembreteDeAtividade()
        listaEnviada = null
        conteudoEnviado = null
        atualizarEcras(forcar = true)
        lerCaldeiraECasa()
        treinos()
        pedir(SYNC_OK) {
            if (!protocoloPronto) registar("Withings: ligado")
            protocoloPronto = true
            // as que chegaram durante a sincronização ainda não estão na lista
            treinos()
            handler.removeCallbacks(lerPassos)
            lerPassos.run()
            estado("ligado")
            talvezAtivarAncs()
        }
    }

    private fun bateria(r: Recebida) {
        val b = r.bloco(B_BATTERY) ?: return
        if (b.dados.isEmpty()) return
        bateria = b.dados[0].toInt() and 0xFF
        eventos.atualizado()
    }

    // ---- mensagens ----

    private fun pedir(
        tipo: Int, blocos: List<ByteArray> = emptyList(), fim: Boolean = false, esperar: Boolean = true,
        aoResponder: (Recebida) -> Unit = {},
    ) {
        fila.addLast(Pedido(tipo, mensagem(tipo, blocos, fim), esperar, aoResponder))
        if (atual == null) proximo()
    }

    private fun proximo() {
        val p = fila.removeFirstOrNull() ?: return
        enviar(p.bytes)
        if (!p.esperar) return proximo()
        atual = p
        handler.postDelayed(semResposta, ESPERA_RESPOSTA_MS)
    }

    /** Em pedaços do MTU, sem resposta, como o Gadgetbridge. */
    private fun enviar(bytes: ByteArray) {
        val g = gatt ?: return
        val u = escrita ?: return
        registarMensagem("→", bytes)
        val pedaco = maxOf(20, mtu - 3)
        var i = 0
        while (i < bytes.size) {
            g.escrever(u, bytes.copyOfRange(i, min(bytes.size, i + pedaco)), semResposta = true)
            i += pedaco
        }
    }

    override fun mudou(uuid: UUID, valor: ByteArray) {
        if (uuid != escrita || valor.isEmpty()) return
        val m = aMontar ?: if (valor[0] == 1.toByte()) ByteArrayOutputStream().also { aMontar = it } else return
        m.write(valor)
        val tudo = m.toByteArray()
        if (tudo.size < 5) return
        val comprimento = ((tudo[3].toInt() and 0xFF) shl 8) or (tudo[4].toInt() and 0xFF)
        if (tudo.size - 5 < comprimento) return
        aMontar = null
        registarMensagem("←", tudo)
        receber(ler(tudo))
    }

    private fun ler(tudo: ByteArray): Recebida {
        val b = ByteBuffer.wrap(tudo)
        b.get()
        val tipoBruto = b.getShort().toInt() and 0xFFFF
        val comprimento = b.getShort().toInt() and 0xFFFF
        val fim = min(tudo.size, 5 + comprimento)
        val blocos = ArrayList<Bloco>()
        while (b.position() + 4 <= fim) {
            val t = b.getShort().toInt() and 0xFFFF
            val n = b.getShort().toInt() and 0xFFFF
            if (b.position() + n > fim) break
            blocos += Bloco(t, ByteArray(n).also { b.get(it) })
        }
        return Recebida(tipoBruto and 0x3FFF, tipoBruto and 0xC000 != 0, blocos)
    }

    private fun receber(r: Recebida) {
        if (r.doRelogio) return pedidoDoRelogio(r)
        if (r.tipo == CHALLENGE) return desafio(r)
        val p = atual ?: return
        // as mensagens que o relógio não conhece têm por resposta um TRANSFER_COMPLETE com o tipo delas e o erro
        val recusada = r.bloco(B_RESULTADO)?.dados?.takeIf { r.tipo == TRANSFER_COMPLETE && it.size >= 2 }
            ?.let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
        if (p.tipo != r.tipo && p.tipo != recusada) return
        handler.removeCallbacks(semResposta)
        atual = null
        p.aoResponder(r)
        // o aoResponder pode já ter mandado o pedido seguinte: um de cada vez
        if (atual == null) proximo()
    }

    /** O que o relógio inicia: sincronização, ícones e letras; o resto vai para o registo (uma vez por tipo). */
    private fun pedidoDoRelogio(r: Recebida) {
        when (r.tipo) {
            SYNC -> {
                enviar(mensagem(SYNC or RESPOSTA))
                if (protocoloPronto) {
                    pedir(SET_TIME, listOf(hora()))
                    pedir(SYNC_OK)
                }
            }
            GET_NOTIFICATION -> icone(r)
            GET_UNICODE_GLYPH -> glifos(r)
            START_LIVE_WORKOUT -> treinoComecou(r)
            STOP_LIVE_WORKOUT -> treinoAcabou(r)
            else -> if (ordensDoRelogio.add(r.tipo)) {
                registar("Withings: o relógio mandou a mensagem 0x%04x (%s)".format(
                    r.tipo, r.blocos.joinToString { "0x%04x:%d".format(it.tipo, it.dados.size) }))
            }
        }
    }

    // ---- notificações (ANCS) ----

    private fun abrirServidor(depois: () -> Unit) {
        val s = contexto.getSystemService(BluetoothManager::class.java).openGattServer(contexto, servidorCallback)
        if (s == null) {
            registar("Withings: o Android não abriu o servidor GATT")
            return
        }
        servidor = s
        val servico = BluetoothGattService(ANCS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        fun avisavel(uuid: UUID) = BluetoothGattCharacteristic(uuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ))
        }
        fonte = avisavel(FONTE).also { servico.addCharacteristic(it) }
        servico.addCharacteristic(BluetoothGattCharacteristic(CONTROLO, BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE))
        dados = avisavel(DADOS).also { servico.addCharacteristic(it) }
        aoAdicionarServico = depois
        s.addService(servico)
    }

    private val servidorCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) registar("Withings: serviço ANCS recusado ($status)")
                aoAdicionarServico?.invoke()
                aoAdicionarServico = null
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor,
        ) {
            servidor?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0, 0))
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor, preparedWrite: Boolean,
            responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) servidor?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val ligado = value.size >= 2 && value[0] == 1.toByte() && value[1] == 0.toByte()
            val c = descriptor.characteristic?.uuid
            handler.post {
                when (c) {
                    FONTE -> subscreveuFonte = ligado
                    DADOS -> subscreveuDados = ligado
                }
                talvezAtivarAncs()
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) servidor?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (characteristic.uuid == CONTROLO) handler.post { pedidoDeAtributos(value) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post {
                handler.removeCallbacks(servidorPreso)
                aEnviarAoServidor = false
                proximoAoServidor()
            }
        }
    }

    /** Com as duas subscrições e o protocolo pronto, ativa as notificações e reenvia as que o relógio não pediu. */
    private fun talvezAtivarAncs() {
        if (!subscreveuFonte || !subscreveuDados || !protocoloPronto || !ativarAncs) return
        ativarAncs = false
        ativarNotificacoes {
            ancsAtivo = true
            val porPedir = avisos.values.filter { it.fase == 0 }
            if (porPedir.isNotEmpty()) registar("Withings: a reenviar ${porPedir.size} notificações por pedir")
            porPedir.forEach { enviarAdicionado(it) }
        }
    }

    /**
     * O estado ANCS e as "feature tags" (as que a app da Withings manda, mais as notificações), com os dois "commits"
     * sem os quais o relógio só pede a app.
     */
    private fun ativarNotificacoes(depois: () -> Unit) {
        pedir(SET_ANCS_STATUS, listOf(bloco(B_ANCS_STATUS, byteArrayOf(1))))
        val tags = listOf(0x03, 0x05, TAG_NOTIFICACOES, 0x35, 0x47, 0x58, 0x68, 0x71).map {
            bloco(B_FEATURE_TAG, ByteBuffer.allocate(10).putShort(it.toShort()).putInt(0).putInt(0).array())
        }
        pedir(SET_FEATURE_TAGS, listOf(bloco(B_FEATURE_TAGS_USER_ID, inteiros(0))) + tags, fim = true)
        pedir(COMMIT_FEATURE_TAGS)
        pedir(COMMIT_NOTIFICATION_CONFIG)
        pedir(GET_ANCS_STATUS) { depois() }
    }

    /** Uma notificação nova (ou com mensagem nova) que alerta: substitui a anterior da mesma chave. */
    fun nova(p: Ouvinte.Pendente) = handler.post {
        avisos.remove(p.chave)?.let { notificarServidor(fonte, fonteAncs(EVENTO_REMOVIDA, it.uid)) }
        val a = aviso(p)
        avisos[p.chave] = a
        if (ancsAtivo) enviarAdicionado(a)
        if (protocoloPronto) treinos()
        ponteiroDosPassos()
    }

    /** O [Aviso] de [p]: o nome inteiro e as mensagens para o relógio, o primeiro nome e a última para os treinos. */
    private fun aviso(p: Ouvinte.Pendente): Aviso {
        val texto = p.mensagens.joinToString(" ").replace(Regex("\\s+"), " ").trim().ifEmpty { p.titulo }
        val resumo = p.mensagens.lastOrNull()?.replace(Regex("\\s+"), " ")?.trim().orEmpty().ifEmpty { p.titulo }
        return Aviso(p.chave, proximoUid++, appDe(p.chave), p.nomeInteiro, texto, p.icone, p.nome, resumo, p.quando)
    }

    /**
     * As notificações que já estavam pendentes quando a Swatchy arrancou (o [Ouvinte] só passa as novas, em [nova]):
     * entram na lista de treinos e no ponteiro dos passos como já entregues, sem irem ao relógio como novas (não vibra
     * por notificações antigas), pela ordem da hora delas. Uma vez depois do arranque, com a [lista] do [Ouvinte]
     * (na sincronização, se ele já estiver ligado, ou na primeira que ele mandar).
     */
    private fun carregarPendentes(lista: List<Ouvinte.Pendente>? = Nucleo.ouvinte?.lista) {
        if (pendentesCarregados || lista == null) return
        pendentesCarregados = true
        val faltam = lista.filter { it.chave !in avisos }
        if (faltam.isEmpty()) return
        for (p in faltam) avisos[p.chave] = aviso(p).also { it.fase = 2 }
        val ordenados = avisos.values.sortedBy { it.quando }
        avisos.clear()
        for (a in ordenados) avisos[a.chave] = a
        registar("Withings: ${faltam.size} notificações já pendentes carregadas para os treinos e o ponteiro")
    }

    /** As pendentes que saíram da lista do [Ouvinte] saem também do relógio. */
    fun lista(l: List<Ouvinte.Pendente>) = handler.post {
        carregarPendentes(l)
        val ficam = l.map { it.chave }.toSet()
        for (chave in avisos.keys.filter { it !in ficam && it != chaveDeTeste }) {
            val a = avisos.remove(chave) ?: continue
            if (ancsAtivo) notificarServidor(fonte, fonteAncs(EVENTO_REMOVIDA, a.uid))
        }
        if (protocoloPronto) treinos()
        ponteiroDosPassos()
    }

    /**
     * O ponteiro dos passos como indicador das notificações pendentes: lêem-se os passos do dia ([LER_PASSOS]) e o
     * objetivo passa a ser o que põe o ponteiro [DIVISOES_POR_NOTIFICACAO] das [DIVISOES] do mostrador à frente por
     * cada uma, até [FRACAO_MAXIMA] da volta (no objetivo, o relógio podia festejá-lo); sem nenhuma,
     * [OBJETIVO_SEM_PENDENTES], que o deixa quase no zero. Com 0 passos não há objetivo que o mexa. Só se manda quando
     * muda ([objetivoEnviado]).
     */
    private fun ponteiroDosPassos() {
        if (!protocoloPronto) return
        pedir(LER_PASSOS, listOf(bloco(B_LER_PASSOS, byteArrayOf(4)))) { r ->
            val passos = r.bloco(B_PASSOS)?.dados?.takeIf { it.size >= 4 }?.let { ByteBuffer.wrap(it).int }
                ?: return@pedir
            val n = avisos.size
            val fracao = min(n * DIVISOES_POR_NOTIFICACAO / DIVISOES.toDouble(), FRACAO_MAXIMA)
            val objetivo = if (n == 0 || passos <= 0) OBJETIVO_SEM_PENDENTES else ceil(passos / fracao).toInt()
            if (objetivo == objetivoEnviado) return@pedir
            objetivoEnviado = objetivo
            registar("Withings: ponteiro dos passos: $n pendentes, $passos passos, objetivo $objetivo")
            pedir(SET_ACTIVITY_TARGET, listOf(bloco(B_ACTIVITY_TARGET, inteiros(0, objetivo))))
        }
    }

    /**
     * O [ponteiroDosPassos] e a [lerCaldeiraECasa] de [INTERVALO_PASSOS_MS] em [INTERVALO_PASSOS_MS], com os passos que
     * se vão dando, a temperatura da caldeira e se estás em casa.
     */
    private val lerPassos: Runnable = object : Runnable {
        override fun run() {
            ponteiroDosPassos()
            lerCaldeiraECasa()
            handler.postDelayed(this, INTERVALO_PASSOS_MS)
        }
    }

    /**
     * O relógio começou um treino (a entrada da última notificação, [treinos]). Responde-se com o GPS desligado, como
     * no Gadgetbridge: sem resposta, o relógio repete o início de 1 a 3 s em 3 s. Uma vez por treino (pela hora de
     * início), reenvia-se a notificação e, passados [PAUSA_FIM_TREINO_MS], pede-se ao relógio que acabe o treino
     * (experiência: o que ele responder fica nas mensagens).
     */
    private fun treinoComecou(r: Recebida) {
        enviar(mensagem(START_LIVE_WORKOUT or RESPOSTA, listOf(bloco(B_WORKOUT_GPS_STATE, byteArrayOf(0, 0)))))
        val inicio = r.bloco(B_TREINO_INICIO)?.dados?.toList()
        if (inicio == null || inicio == ultimoTreino) return
        ultimoTreino = inicio
        val codigo = codigoDoTreino(r)
        if (codigo == CODIGO_PROCURAR) {
            registar("Withings: procurar telemóvel: a tocar até acabares o treino")
            eventos.tocarTelemovel(true)
            return
        }
        val a = entradasTreino[codigo]?.let { avisos[it] }
        when {
            codigo == CODIGO_AQUECER -> aquecerCaldeira()
            a == null -> registar("Withings: treino começado, sem notificação para reenviar")
            else -> {
                registar("Withings: treino começado: a reenviar ${a.nome} (${a.app})")
                reenviar(a)
            }
        }
        val ligacao = ligacoes
        handler.postDelayed({
            if (ligacao != ligacoes || gatt == null) return@postDelayed
            registar("Withings: a pedir ao relógio que acabe o treino")
            enviar(mensagem(STOP_LIVE_WORKOUT))
        }, PAUSA_FIM_TREINO_MS)
    }

    /** O "Aquecer agora" da caldeira no Home Assistant ([Caldeira.aquecer]), noutra thread, pela lista de treinos. */
    private fun aquecerCaldeira() = thread {
        val r = try {
            caldeira.aquecer()
        } catch (e: Exception) {
            "falhou: $e"
        }
        handler.post { registar("Withings: aquecer a caldeira: $r") }
    }

    /** O relógio acabou um treino: o de procurar o telemóvel cala-o (os outros acaba-os a Swatchy, [treinoComecou]). */
    private fun treinoAcabou(r: Recebida) {
        if (codigoDoTreino(r) != CODIGO_PROCURAR) return
        registar("Withings: procurar telemóvel: treino acabado, a calar o telemóvel")
        eventos.tocarTelemovel(false)
    }

    /** O código do desporto do treino que o relógio começou ou acabou. */
    private fun codigoDoTreino(r: Recebida) = r.bloco(B_TIPO_TREINO)?.dados?.takeIf { it.size >= 2 }
        ?.let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }

    /** [a] outra vez, como nova: sai do relógio e volta com outro UID. */
    private fun reenviar(a: Aviso) {
        if (ancsAtivo) notificarServidor(fonte, fonteAncs(EVENTO_REMOVIDA, a.uid))
        val nova = Aviso(a.chave, proximoUid++, a.app, a.nome, a.texto, a.icone, a.primeiro, a.resumo, a.quando)
        avisos.remove(a.chave)
        avisos[a.chave] = nova
        if (ancsAtivo) enviarAdicionado(nova)
    }

    /**
     * O lembrete de atividade do relógio ("Make sure to move a bit this afternoon") desligado: o aviso local 4, como no
     * Gadgetbridge (a app da Withings ligava-o). Na instalação e em cada ligação.
     */
    private fun semLembreteDeAtividade() = pedir(SET_LOCAL_NOTIFICATIONS,
        listOf(bloco(B_LOCAL_NOTIFICATION, byteArrayOf(0, 0, 0, AVISO_LEMBRETE_ATIVIDADE, 0))), fim = true)

    /**
     * Os ecrãs personalizados, pela ordem da lista e com as duas linhas de cada um: as notificações pendentes mais
     * recentes, uma por ecrã de [ECRAS_NOTIFICACAO] (o primeiro nome, curto, e a última mensagem, que o relógio faz
     * deslizar, só com a letra do relógio e cortados entre palavras em [MAXIMO_LINHA_ECRA] bytes), e a caldeira, se
     * estiveres em casa. Cabem os que sobram dos [ECRAS] de fábrica em [MAXIMO_ECRAS]; as notificações vão primeiro.
     */
    private fun ecrasPersonalizados(): Map<Int, Pair<String, String>> {
        val m = LinkedHashMap<Int, Pair<String, String>>()
        avisos.values.reversed().take(ECRAS_NOTIFICACAO.size).forEachIndexed { i, a ->
            m[ECRAS_NOTIFICACAO[i]] = cortado(naLetraDoRelogio(a.primeiro), MAXIMO_LINHA_ECRA) to
                cortado(naLetraDoRelogio(a.resumo), MAXIMO_LINHA_ECRA)
        }
        val t = temperaturaCaldeira
        if (t != null && emCasa && temCaldeira()) m[ECRA_CALDEIRA] = "Caldeira" to "$t °C"
        while (m.size > MAXIMO_ECRAS - ECRAS.size) m.remove(m.keys.last())
        return m
    }

    /**
     * A lista de ecrãs ([ecrasPersonalizados] à frente, depois os de [ECRAS], a começar pelo dos treinos) e o conteúdo
     * dos personalizados, cada um só quando muda ([listaEnviada], [conteudoEnviado]); [forcar] na sincronização, antes
     * do SYNC_OK. Os personalizados são como os "nudges" que a app da Withings recebe do servidor dela (a API de
     * parceiros: até 2 linhas de 15 caracteres; o relógio faz deslizar o texto comprido): cada linha é uma mensagem do
     * ecrã (CUSTO_SCREEN_SET: o utilizador, início e fim, o ecrã, o estilo e o texto, até 64 bytes), com o estilo
     * [ESTILO_LINHA_1] ou [ESTILO_LINHA_2]. Cada CUSTO_SCREEN_SET substitui o conteúdo de todos, por isso vão sempre
     * todos, como na app. Com uma só mensagem o ecrã fica preto; o ícone (como nos treinos, 28×28) não aparece; com
     * mais de [MAXIMO_ECRAS] na lista o relógio reinicia.
     */
    private fun atualizarEcras(forcar: Boolean = false) {
        if (gatt == null || !(protocoloPronto || forcar)) return
        val m = ecrasPersonalizados()
        val lista = m.keys.toList()
        if (lista != listaEnviada) {
            listaEnviada = lista
            pedir(SET_SCREEN_LIST, lista.map { ecra(it, 0, ORIGEM_PROPRIA) } +
                ECRAS.map { (id, lugar) -> ecra(id, lugar, ORIGEM_DE_FABRICA) }, fim = true)
        }
        if (m.isEmpty() || m == conteudoEnviado) return
        conteudoEnviado = m
        val agora = (System.currentTimeMillis() / 1000).toInt()
        val linha = { id: Int, texto: String, estilo: Byte ->
            val b = texto.toByteArray()
            bloco(B_CUSTO_SCREEN, ByteBuffer.allocate(18 + b.size).putInt(ID_UTILIZADOR).putInt(agora - 3600)
                .putInt(agora + VALIDADE_ECRA_S).putInt(id).put(estilo).put(b.size.toByte()).put(b).array())
        }
        pedirEmPartes(CUSTO_SCREEN_SET, m.flatMap { (id, l) ->
            listOf(linha(id, l.first, ESTILO_LINHA_1), linha(id, l.second, ESTILO_LINHA_2))
        })
    }

    /**
     * [blocos] em mensagens [tipo] de até [MAXIMO_TREINOS] bytes, só a última com o fim e à espera da resposta, como a
     * app da Withings e o Gadgetbridge fazem com a lista de treinos: uma mensagem de ecrãs personalizados de ~280 bytes
     * fez o relógio reiniciar a cada ligação.
     */
    private fun pedirEmPartes(tipo: Int, blocos: List<ByteArray>) {
        val grupos = ArrayList<List<ByteArray>>()
        var grupo = ArrayList<ByteArray>()
        for (b in blocos) {
            if (grupo.isNotEmpty() && grupo.sumOf { it.size } + b.size > MAXIMO_TREINOS) {
                grupos += grupo
                grupo = ArrayList()
            }
            grupo += b
        }
        grupos += grupo
        grupos.forEachIndexed { i, g ->
            val ultima = i == grupos.lastIndex
            pedir(tipo, g, fim = ultima, esperar = ultima)
        }
    }

    /** Um ecrã da lista: o identificador, o utilizador, início e fim (0, sempre), o lugar de fábrica e a origem. */
    private fun ecra(id: Int, lugar: Int, origem: Int) = bloco(B_SCREEN_SETTINGS, ByteBuffer.allocate(18).putInt(id)
        .putInt(ID_UTILIZADOR).putInt(0).putInt(0).put(lugar.toByte()).put(origem.toByte()).array())

    private fun temCaldeira() = defs.haEndereco != null && defs.caldeiraSonda != null

    /**
     * A temperatura da caldeira e se estás em casa (a pessoa das Definições em "home"; sem pessoa, sempre), no Home
     * Assistant, noutra thread, para o ecrã da caldeira ([atualizarEcras]). O que não se conseguir ler fica como
     * estava.
     */
    private fun lerCaldeiraECasa() {
        if (!temCaldeira()) return
        thread {
            val t = try {
                caldeira.temperatura()
            } catch (e: Exception) {
                handler.post { registar("Withings: caldeira por ler: $e") }
                null
            }
            val pessoa = defs.pessoaHa
            val casa = if (pessoa == null) true else runCatching { caldeira.estado(pessoa) == "home" }.getOrNull()
            handler.post {
                if (t != null) temperaturaCaldeira = t
                if (casa != null && casa != emCasa) {
                    emCasa = casa
                    registar("Withings: " + if (casa) "em casa: com o ecrã da caldeira"
                        else "fora de casa: sem o ecrã da caldeira")
                }
                atualizarEcras()
            }
        }
    }

    /**
     * Os ecrãs personalizados ([atualizarEcras]) e a lista de treinos do relógio como lista das notificações
     * pendentes: uma entrada por cada, da mais recente, até
     * uma por código de [CODIGOS_TREINO] (desportos de interior, sem GPS), com o primeiro nome e o resumo da última
     * mensagem, só com a letra do relógio ([naLetraDoRelogio]) e cortado entre palavras em [MAXIMO_NOME_TREINO] bytes
     * (sem reticências), e o ícone dela (20×20 e 28×28); no fim, "Aquecer caldeira" ([CODIGO_AQUECER]), se houver
     * Home Assistant e sonda, e sempre "Procurar telemóvel" ([CODIGO_PROCURAR]), no máximo [MAXIMO_ENTRADAS_TREINO]
     * entradas. Pelo código se sabe qual se escolheu ([entradasTreino], [treinoComecou]). Só se manda quando muda
     * ([treinosEnviados]). Vai em mensagens de até [MAXIMO_TREINOS] bytes, como na app da Withings e no Gadgetbridge,
     * só a última com o fim e à espera da resposta.
     */
    private fun treinos() {
        atualizarEcras()
        val fixas = if (temCaldeira()) 2 else 1
        val lista = avisos.values.reversed().take(min(CODIGOS_TREINO.size, MAXIMO_ENTRADAS_TREINO - fixas))
        val assinatura = lista.map { listOf(it.chave, it.primeiro, it.resumo) }
        if (assinatura == treinosEnviados) return
        treinosEnviados = assinatura
        entradasTreino = lista.mapIndexed { i, a -> CODIGOS_TREINO[i] to a.chave }.toMap()
        val blocos = ArrayList<ByteArray>()
        lista.forEachIndexed { i, a ->
            val nome = cortado(naLetraDoRelogio("${a.primeiro}: ${a.resumo}"), MAXIMO_NOME_TREINO)
            blocos += entradaTreino(CODIGOS_TREINO[i], MODO_SEM_GPS, MARCAS_SEM_GPS, nome, a.icone)
        }
        if (temCaldeira()) blocos += entradaTreino(CODIGO_AQUECER, MODO_SEM_GPS, MARCAS_SEM_GPS, "Aquecer caldeira",
            Icon.createWithResource(contexto, R.drawable.ic_flame))
        blocos += entradaTreino(CODIGO_PROCURAR, MODO_SEM_GPS, MARCAS_SEM_GPS, "Procurar telemóvel",
            Icon.createWithResource(contexto, R.drawable.ic_phone_outline))
        pedirEmPartes(SET_WORKOUT_SCREEN, blocos)
    }

    /** Os blocos de uma entrada da lista de treinos: código, nome, modo e marcas, e o ícone em 20×20 e 28×28. */
    private fun entradaTreino(codigo: Int, modo: Byte, marcas: Short, nome: String, icone: Icon?): List<ByteArray> {
        val n = nome.toByteArray()
        val blocos = arrayListOf(bloco(B_WORKOUT_SCREEN, ByteBuffer.allocate(9 + n.size).putInt(codigo).put(0)
            .put(n.size.toByte()).put(n).put(modo).putShort(marcas).array()))
        listOf(20, 28).forEachIndexed { i, lado ->
            blocos += bloco(B_IMAGE_META, byteArrayOf(i.toByte(), lado.toByte(), lado.toByte()))
            blocos += pedacosDeImagem(umBit(desenhar(icone, lado, lado)))
        }
        return blocos
    }

    private fun enviarAdicionado(a: Aviso) {
        a.enviadoEm = System.currentTimeMillis()
        notificarServidor(fonte, fonteAncs(EVENTO_ADICIONADA, a.uid, a.categoria))
        handler.postDelayed({ verificar(a) }, ESPERA_PEDIDO_MS)
    }

    /**
     * Passado [ESPERA_PEDIDO_MS] de enviar [a]: se o relógio nem a pediu, a sessão ANCS está presa (liga-se de novo, no
     * máximo de [INTERVALO_RECUPERACAO_MS] em [INTERVALO_RECUPERACAO_MS], e ela é reenviada); se pediu a app mas não o
     * texto, recebeu-a e não a mostrou.
     */
    private fun verificar(a: Aviso) {
        if (avisos[a.chave] !== a) return
        when (a.fase) {
            0 -> {
                val agora = System.currentTimeMillis()
                if (agora - ultimaRecuperacao < INTERVALO_RECUPERACAO_MS) {
                    registar("Withings: ${a.nome} (${a.app}) por entregar")
                    return
                }
                ultimaRecuperacao = agora
                registar("Withings: ${a.nome} (${a.app}) não pedida pelo relógio em ${ESPERA_PEDIDO_MS / 1000} s: " +
                    "a ligar de novo para a reenviar")
                religar()
            }
            1 -> if (!a.naoMostradaRegistada) {
                a.naoMostradaRegistada = true
                registar("Withings: ${a.nome} (${a.app}) recebida pelo relógio, mas sem pedir o texto")
            }
        }
    }

    /** `comando | UID (LE) | atributos`: cada um com o tamanho máximo (u16 LE) nos ids 1 a 3. */
    private fun pedidoDeAtributos(valor: ByteArray) {
        if (valor.size < 5) return
        val b = ByteBuffer.wrap(valor).order(ByteOrder.LITTLE_ENDIAN)
        b.get()
        val uid = b.getInt()
        val pedidos = ArrayList<Pair<Int, Int>>()
        while (b.hasRemaining()) {
            val id = b.get().toInt() and 0xFF
            val maximo = if (id in 1..3 && b.remaining() >= 2) b.getShort().toInt() and 0xFFFF else 0
            pedidos += id to maximo
        }
        val a = avisos.values.firstOrNull { it.uid == uid } ?: chamada?.takeIf { it.uid == uid }
        val resposta = ByteArrayOutputStream()
        resposta.write(0)
        resposta.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(uid).array())
        for ((id, maximo) in pedidos) {
            val v = if (a == null) "" else when (id) {
                0 -> if (a.categoria == CATEGORIA_CHAMADA) a.app else "${a.app}$SUFIXO_ICONES"
                1 -> a.nome
                3 -> a.texto
                else -> ""
            }.replace('\n', ' ').replace('\r', ' ')
            val bytes = ateBytes(v, maximo)
            resposta.write(id)
            resposta.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(bytes.size.toShort()).array())
            resposta.write(bytes)
        }
        val tudo = resposta.toByteArray()
        var i = 0
        while (i < tudo.size) {
            notificarServidor(dados, tudo.copyOfRange(i, min(tudo.size, i + PEDACO_ANCS)))
            i += PEDACO_ANCS
        }
        if (tudo.size % PEDACO_ANCS == 0) notificarServidor(dados, ByteArray(0))
        if (a == null) {
            notificarServidor(fonte, fonteAncs(EVENTO_REMOVIDA, uid))
            return
        }
        if (pedidos.any { it.first == 1 || it.first == 3 }) {
            if (a.fase < 2) {
                registar("Withings: ${a.nome} (${a.app}) entregue ao relógio em %.1f s".format(
                    (System.currentTimeMillis() - a.enviadoEm) / 1000.0))
            }
            a.fase = 2
        } else if (a.fase == 0) {
            a.fase = 1
        }
    }

    /** `evento | flags (importante) | categoria | contagem | UID`, em little-endian. */
    private fun fonteAncs(evento: Int, uid: Int, categoria: Int = 0): ByteArray {
        val adicionada = evento == EVENTO_ADICIONADA
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put(evento.toByte()).put((if (adicionada) 0x02 else 0).toByte()).put(categoria.toByte())
            .put((if (adicionada) 1 else 0).toByte()).putInt(uid).array()
    }

    /** Os avisos do servidor GATT um de cada vez: o seguinte só depois do onNotificationSent do anterior. */
    private fun notificarServidor(c: BluetoothGattCharacteristic?, valor: ByteArray) {
        c ?: return
        paraOServidor.addLast(c to valor)
        if (!aEnviarAoServidor) proximoAoServidor()
    }

    private fun proximoAoServidor() {
        val (c, valor) = paraOServidor.removeFirstOrNull() ?: return
        val s = servidor ?: return
        aEnviarAoServidor = true
        val r = try {
            s.notifyCharacteristicChanged(dispositivo, c, false, valor)
        } catch (e: RuntimeException) {
            registar("Withings: aviso ANCS rebentou: $e")
            -1
        }
        if (r != BluetoothStatusCodes.SUCCESS) {
            aEnviarAoServidor = false
            if (r != -1) registar("Withings: aviso ANCS recusado pelo Android ($r)")
            return proximoAoServidor()
        }
        handler.postDelayed(servidorPreso, ESPERA_PEDIDO_MS)
    }

    // ---- ícones e letras ----

    /**
     * O ícone da app [B_APP_ID], a 1 bit, no máximo [LARGURA_ICONE]×[ALTURA_ICONE] (o ScanWatch 2 pede 34×34; o
     * Gadgetbridge não passa de 22×24, porque rebentava). O desenho ocupa-o todo ([desenhar]).
     */
    private fun icone(r: Recebida) {
        val app = r.bloco(B_APP_ID) ?: return
        val meta = r.bloco(B_IMAGE_META) ?: return
        if (meta.dados.size < 3) return
        var largura = meta.dados[1].toInt() and 0xFF
        var altura = meta.dados[2].toInt() and 0xFF
        if (largura == 0 || altura == 0 || largura > LARGURA_ICONE || altura > ALTURA_ICONE) {
            largura = LARGURA_ICONE
            altura = ALTURA_ICONE
        }
        val nome = String(app.dados, 1, minOf(app.dados.size - 1, app.dados[0].toInt() and 0xFF))
            .removeSuffix(SUFIXO_ICONES)
        val dona = avisos.values.lastOrNull { it.app == nome } ?: chamada?.takeIf { it.app == nome }
        val imagem = desenhar(dona?.icone, largura, altura)
        val metaResposta = bloco(B_IMAGE_META, byteArrayOf(meta.dados[0], largura.toByte(), altura.toByte()))
        enviar(mensagem(GET_NOTIFICATION or RESPOSTA, listOf(bloco(B_APP_ID, app.dados), metaResposta) +
            pedacosDeImagem(umBit(imagem)), fim = true))
    }

    /**
     * [icone] a branco, o maior que cabe em [largura]×[altura] sem deformar: os ícones da barra trazem margem
     * transparente, por isso desenha-se grande ([LADO_GRANDE]), corta-se à volta do que tem tinta (alfa de metade
     * para cima, como no [umBit]) e escala-se até tocar nas bordas, ao centro. Vazio sem ícone ou sem tinta.
     */
    private fun desenhar(icone: Icon?, largura: Int, altura: Int): Bitmap {
        val imagem = Bitmap.createBitmap(largura, altura, Bitmap.Config.ARGB_8888)
        val d = icone?.let { runCatching { it.loadDrawable(contexto) }.getOrNull() } ?: return imagem
        val w0 = d.intrinsicWidth.takeIf { it > 0 } ?: LADO_GRANDE
        val h0 = d.intrinsicHeight.takeIf { it > 0 } ?: LADO_GRANDE
        val e = LADO_GRANDE.toFloat() / maxOf(w0, h0)
        val gw = (w0 * e).roundToInt().coerceAtLeast(1)
        val gh = (h0 * e).roundToInt().coerceAtLeast(1)
        val grande = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, gw, gh)
        d.setTint(Color.WHITE)
        d.draw(Canvas(grande))
        val px = IntArray(gw * gh).also { grande.getPixels(it, 0, gw, 0, 0, gw, gh) }
        var x0 = gw
        var y0 = gh
        var x1 = -1
        var y1 = -1
        for (y in 0 until gh) for (x in 0 until gw) {
            if (Color.alpha(px[y * gw + x]) < 128) continue
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        if (x1 < 0) return imagem
        val cw = x1 - x0 + 1
        val ch = y1 - y0 + 1
        val s = min(largura.toFloat() / cw, altura.toFloat() / ch)
        val dw = (cw * s).roundToInt().coerceIn(1, largura)
        val dh = (ch * s).roundToInt().coerceIn(1, altura)
        val l = (largura - dw) / 2
        val t = (altura - dh) / 2
        Canvas(imagem).drawBitmap(grande, Rect(x0, y0, x1 + 1, y1 + 1), Rect(l, t, l + dw, t + dh),
            Paint(Paint.FILTER_BITMAP_FLAG))
        return imagem
    }

    /** As letras que o relógio não tem (os acentos), desenhadas na altura pedida. */
    private fun glifos(r: Recebida) {
        val meta = r.bloco(B_IMAGE_META) ?: return
        if (meta.dados.size < 3) return
        val larguraMaxima = (meta.dados[1].toInt() and 0xFF).takeIf { it > 0 } ?: 32
        val altura = (meta.dados[2].toInt() and 0xFF).takeIf { it > 0 } ?: 16
        for (g in r.blocos.filter { it.tipo == B_GLYPH_ID && it.dados.size >= 4 }) {
            val codigo = ByteBuffer.wrap(g.dados).order(ByteOrder.LITTLE_ENDIAN).getInt()
            val letra = String(Character.toChars(codigo))
            val tinta = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = altura.toFloat() }
            while (tinta.descent() - tinta.ascent() > altura && tinta.textSize > 4) tinta.textSize -= 1
            val largura = tinta.measureText(letra).toInt().coerceIn(1, larguraMaxima)
            val imagem = Bitmap.createBitmap(largura, altura, Bitmap.Config.ARGB_8888)
            Canvas(imagem).drawText(letra, 0f, -tinta.ascent(), tinta)
            val metaResposta = bloco(B_IMAGE_META, byteArrayOf(meta.dados[0], largura.toByte(), altura.toByte()))
            enviar(mensagem(GET_UNICODE_GLYPH or RESPOSTA, listOf(bloco(B_GLYPH_ID, g.dados), metaResposta) +
                pedacosDeImagem(umBit(imagem)), fim = true))
        }
    }

    /** Coluna a coluna, ⌈altura/8⌉ bytes por coluna, o bit `linha % 8` aceso onde o alfa passa de metade. */
    private fun umBit(imagem: Bitmap): ByteArray {
        val porColuna = (imagem.height + 7) / 8
        val bytes = ByteArray(porColuna * imagem.width)
        for (x in 0 until imagem.width) for (y in 0 until imagem.height) {
            if (Color.alpha(imagem.getPixel(x, y)) >= 128) {
                val i = porColuna * x + y / 8
                bytes[i] = (bytes[i].toInt() or (1 shl (y % 8))).toByte()
            }
        }
        return bytes
    }

    /** Em blocos de dados de imagem de até 64 bytes, cada um com o comprimento à frente. */
    private fun pedacosDeImagem(bytes: ByteArray): List<ByteArray> {
        if (bytes.isEmpty()) return listOf(bloco(B_IMAGE_DATA, byteArrayOf(0)))
        return (bytes.indices step 64).map { i ->
            val p = bytes.copyOfRange(i, min(bytes.size, i + 64))
            bloco(B_IMAGE_DATA, byteArrayOf(p.size.toByte()) + p)
        }
    }

    // ---- utilitários ----

    private fun registar(texto: String) {
        val f = defs.registoWithings ?: return
        runCatching { f.appendText("${LocalDateTime.now().format(HORA_REGISTO)} $texto\n") }
        eventos.atualizado()
    }

    /**
     * Cada mensagem trocada com o relógio, em [Definicoes.mensagensWithings]: hora, sentido, tipo e blocos
     * (`tipo[comprimento]=` os primeiros bytes), sem os dados do segredo e do desafio. Passado
     * [MAXIMO_REGISTO_MENSAGENS], o ficheiro passa a `.1` e começa outro.
     */
    private fun registarMensagem(sentido: String, bytes: ByteArray) {
        val f = defs.mensagensWithings ?: return
        if (f.length() > MAXIMO_REGISTO_MENSAGENS) f.renameTo(File(f.path + ".1"))
        val tipo = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
        val blocos = ler(bytes).blocos.joinToString(" ") { b ->
            val dados = when {
                b.dados.isEmpty() -> ""
                b.tipo in OCULTOS -> "=…"
                else -> "=" + b.dados.take(BYTES_POR_BLOCO).joinToString("") { "%02x".format(it) } +
                    if (b.dados.size > BYTES_POR_BLOCO) "…" else ""
            }
            "%04x[%d]%s".format(b.tipo, b.dados.size, dados)
        }
        runCatching {
            f.appendText("${LocalDateTime.now().format(HORA_MENSAGEM)} $sentido 0x%04x $blocos\n".format(tipo))
        }
    }

    /** Uma linha para o registo, de fora (o [Ouvinte], as mensagens de voz). */
    fun registarNotificacao(texto: String) = handler.post { registar(texto) }

    companion object {
        /** É um Withings que esta classe conhece, pelo nome com que se anuncia. */
        fun conhece(nome: String?) = nome != null && nome.contains("ScanWatch", ignoreCase = true)

        /** O pacote da app, da chave da notificação (`utilizador|pacote|id|etiqueta|uid`). */
        private fun appDe(chave: String) = chave.split('|').getOrNull(1).orEmpty()

        private fun mensagem(tipo: Int, blocos: List<ByteArray> = emptyList(), fim: Boolean = false): ByteArray {
            val corpo = ByteArrayOutputStream()
            blocos.forEach { corpo.write(it) }
            if (fim) corpo.write(byteArrayOf(1, 0, 0, 0))
            val c = corpo.toByteArray()
            return ByteBuffer.allocate(5 + c.size).put(1).putShort(tipo.toShort()).putShort(c.size.toShort()).put(c)
                .array()
        }

        private fun bloco(tipo: Int, dados: ByteArray = ByteArray(0)) = ByteBuffer.allocate(4 + dados.size)
            .putShort(tipo.toShort()).putShort(dados.size.toShort()).put(dados).array()

        private fun inteiros(vararg v: Int) = ByteBuffer.allocate(4 * v.size).apply { v.forEach { putInt(it) } }.array()

        /**
         * [s] só com o que a letra do relógio tem: na lista de treinos ele não pede o desenho do que lhe falta (como
         * nas notificações, [glifos]) e mostra um quadrado. Pediu o "…" e emojis, nunca letras acentuadas: fica o
         * Latin-1, "…" passa a "..." e o resto sai.
         */
        private fun naLetraDoRelogio(s: String): String {
            val letras = s.replace("…", "...").codePoints().filter { it <= 0xFF }.toArray()
            return String(letras, 0, letras.size).replace(Regex("\\s+"), " ").trim()
        }

        /** [texto] cortado entre palavras em [maximo] bytes, sem reticências: o espaço vai todo para o texto. */
        private fun cortado(texto: String, maximo: Int): String {
            val cabe = { t: String -> t.toByteArray().size <= maximo }
            return if (cabe(texto)) texto
                else cortarEntrePalavras(texto) { cabe(it.removeSuffix(RETICENCIAS)) }.removeSuffix(RETICENCIAS)
        }

        private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        private fun texto(s: String) = s.toByteArray().let { byteArrayOf(it.size.toByte()) + it }

        private fun unidade(tipo: Int, valor: Int) =
            bloco(B_USER_UNIT, ByteBuffer.allocate(6).put(0).put(0).putShort(tipo.toShort()).putShort(valor.toShort())
                .array())

        /**
         * O utilizador: identificador, peso (g, como a app da Withings), altura (cm), sexo (0, como a app), nascimento
         * (s) e nome. A Swatchy não os sabe: vão valores neutros (o relógio usa-os nas calorias e distâncias).
         */
        private fun utilizador(): ByteArray {
            val nome = texto("Swatchy")
            val nascimento = java.time.LocalDate.of(1980, 1, 1).atStartOfDay(ZoneId.of("UTC")).toEpochSecond().toInt()
            return bloco(B_USER, ByteBuffer.allocate(17 + nome.size).putInt(ID_UTILIZADOR).putInt(70_000).putInt(175)
                .put(0).putInt(nascimento).put(nome).array())
        }

        /** 32 letras e algarismos ao acaso, como o segredo que a app da Withings grava. */
        private fun novoSegredo(): String {
            val r = SecureRandom()
            val letras = ('A'..'Z') + ('a'..'z') + ('0'..'9')
            return String(CharArray(32) { letras[r.nextInt(letras.size)] })
        }

        /** A hora: agora, o desvio do fuso, a próxima mudança de hora e o desvio depois dela (segundos). */
        private fun hora(): ByteArray {
            val agora = Instant.now()
            val zona = ZoneId.systemDefault()
            val desvio = zona.rules.getOffset(agora).totalSeconds
            val mudanca = zona.rules.nextTransition(agora)
            return bloco(B_TIME, inteiros(agora.epochSecond.toInt(), desvio,
                mudanca?.instant?.epochSecond?.toInt() ?: 0, mudanca?.offsetAfter?.totalSeconds ?: desvio))
        }

        /** [s] em UTF-8, cortado em [maximo] bytes (0 = sem limite) sem partir nenhum carácter. */
        private fun ateBytes(s: String, maximo: Int): ByteArray {
            if (maximo == 0) return s.toByteArray()
            var fim = s.length
            while (s.substring(0, fim).toByteArray().size > maximo) fim = s.offsetByCodePoints(fim, -1)
            return s.substring(0, fim).toByteArray()
        }

        private val HORA_REGISTO = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val HORA_MENSAGEM = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
        private const val MAXIMO_REGISTO_MENSAGENS = 2_000_000L
        private const val BYTES_POR_BLOCO = 24
        /** Os blocos que não vão para o registo das mensagens: o segredo e o desafio. */
        private val OCULTOS = setOf(B_SECRET_USER, B_SECRET, B_CHALLENGE, B_CHALLENGE_RESPONSE)

        /**
         * A característica de escrita e avisos: ScanWatch 2 / Nova emparelhado (a app da Withings usa a 00000003 só antes
         * de emparelhar), ScanWatch, ScanWatch Light.
         */
        private val ESCRITAS = listOf(
            "00000004-0000-5749-5448-494e47530000",
            "00000024-5749-5448-005d-000000000000",
            "00000024-5749-5448-005f-000000000000",
        ).map(UUID::fromString)
        private val ANCS: UUID = UUID.fromString("10000057-5749-5448-0037-000000000000")
        private val CONTROLO: UUID = UUID.fromString("10000058-5749-5448-0037-000000000000")
        private val FONTE: UUID = UUID.fromString("10000059-5749-5448-0037-000000000000")
        private val DADOS: UUID = UUID.fromString("1000005a-5749-5448-0037-000000000000")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // tipos de mensagem; as DESCONHECIDA_ são as que a app da Withings manda sem se saber para quê
        private const val TRANSFER_COMPLETE = 0x0100
        private const val PROBE = 0x0101
        private const val INITIAL_CONNECT = 0x0111
        private const val SET_USER_UNIT = 0x0112
        private const val SETUP_FINISHED = 0x0113
        private const val SYNC_OK = 0x0115
        private const val MOVE_HAND = 0x011C
        private const val START_HANDS_CALIBRATION = 0x011E
        private const val STOP_HANDS_CALIBRATION = 0x011F
        private const val CHALLENGE = 0x0128
        /** Grava o segredo ([B_SECRET_USER], [B_SECRET]) que o relógio pede daí em diante ([desafio]). */
        private const val SET_SECRET = 0x0134
        /**
         * Sem blocos: a app da Withings manda-a depois de acertar os ponteiros, e o relógio sai do ecrã de instalação e
         * desliga-se (o Gadgetbridge usa-a ao dissociar).
         */
        private const val SAIR_DA_INSTALACAO = 0x0110
        /** Sem blocos: a app da Withings manda-a logo a seguir ao SETUP_FINISHED (não se sabe para quê). */
        private const val DEPOIS_DA_INSTALACAO = 0x0135
        private const val SYNC = 0x0141
        private const val SET_TRACKER_WEAR_POS = 0x014F
        private const val SET_TIME = 0x0501
        private const val SET_USER = 0x0502
        private const val GET_BATTERY = 0x0504
        private const val SET_ACTIVITY_TARGET = 0x050A
        private const val SET_ANCS_STATUS = 0x0929
        private const val GET_ANCS_STATUS = 0x0931
        private const val GET_UNICODE_GLYPH = 0x0963
        private const val GET_NOTIFICATION = 0x0964
        private const val SET_FEATURE_TAGS = 0x0987
        private const val GET_ALARM = 0x0125
        private const val GET_ALARM_SETTINGS = 0x012A
        private const val GET_WORKOUT_SCREEN_LIST = 0x013B
        private const val SET_WORKOUT_SCREEN = 0x013C
        /** O relógio começou um treino (com 0x4000; espera a resposta com o estado do GPS). */
        private const val START_LIVE_WORKOUT = 0x013D
        private const val STOP_LIVE_WORKOUT = 0x013E
        /** Lê o idioma do relógio. */
        private const val GET_LOCALE = 0x0144
        private const val DESCONHECIDA_014E = 0x014E
        private const val GET_TRACKER_WEAR_POS = 0x0150
        /** O conteúdo dos ecrãs personalizados (os da lista de ecrãs com origem diferente de [ORIGEM_DE_FABRICA]). */
        private const val CUSTO_SCREEN_SET = 0x0152
        private const val SET_SCREEN_LIST = 0x050C
        private const val GET_SCREEN_SETTINGS = 0x050D
        private const val GET_ALARM_ENABLED = 0x091A
        private const val DESCONHECIDA_097D = 0x097D
        private const val GLANCE_GET = 0x097B
        private const val SET_HR_ALERT_THRESHOLDS = 0x098E
        private const val SET_LOCAL_NOTIFICATIONS = 0x0990
        private const val DESCONHECIDA_0996 = 0x0996
        /** Lê os passos, a distância e as calorias do dia. */
        private const val LER_PASSOS = 0x09A0
        private const val DESCONHECIDA_09AD = 0x09AD
        private const val DESCONHECIDA_09C1 = 0x09C1
        private const val AUTENTICAR_RELOGIO = 0x09B2
        private const val COMMIT_FEATURE_TAGS = 0x0993
        private const val COMMIT_NOTIFICATION_CONFIG = 0x0994
        /** A resposta a uma mensagem que o relógio iniciou. */
        private const val RESPOSTA = 0x4000

        // tipos de bloco
        private const val B_PROBE = 0x012A
        private const val B_USER_UNIT = 0x0119
        private const val B_CHALLENGE = 0x0122
        private const val B_CHALLENGE_RESPONSE = 0x0123
        private const val B_TRACKER_WEAR_POS = 0x012F
        /** O identificador do utilizador e o segredo, em texto. */
        private const val B_SECRET_USER = 0x0135
        /** O segredo, em texto. */
        private const val B_SECRET = 0x0136
        private const val B_FEATURE_TAGS_USER_ID = 0x0145
        private const val B_TIME = 0x0501
        private const val B_USER = 0x0503
        private const val B_BATTERY = 0x0504
        private const val B_ACTIVITY_TARGET = 0x0511
        private const val B_PROBE_OS_VERSION = 0x0928
        private const val B_ANCS_STATUS = 0x092A
        private const val B_GLYPH_ID = 0x095C
        private const val B_IMAGE_META = 0x095D
        private const val B_IMAGE_DATA = 0x095E
        private const val B_APP_ID = 0x0964
        private const val B_FEATURE_TAG = 0x099C
        /** Na resposta TRANSFER_COMPLETE: o tipo da mensagem (u16) e o erro (i32). */
        private const val B_RESULTADO = 0x0110
        private const val B_DESCONHECIDO_0217 = 0x0217
        private const val B_SCREEN_SETTINGS = 0x0516
        /** Um ecrã personalizado: utilizador, início e fim (u32), o ecrã (u32), o estilo (u8) e a mensagem. */
        private const val B_CUSTO_SCREEN = 0x0148
        /** Uma entrada da lista de treinos: código (u32), 0, nome, modo (u8), marcas (u16). */
        private const val B_WORKOUT_SCREEN = 0x013D
        /** O GPS do telemóvel (u16, 0 desligado), na resposta ao início de um treino. */
        private const val B_WORKOUT_GPS_STATE = 0x0141
        /** O código do desporto (u16), no início e no fim de um treino. */
        private const val B_TIPO_TREINO = 0x0969
        /** A hora de início do treino (u32, segundos), no início dele. */
        private const val B_TREINO_INICIO = 0x0972
        /** O ponteiro (u8) e quantos passos (i16). */
        private const val B_MOVE_HAND = 0x050C
        private const val B_LER_PASSOS = 0x095A
        /** Os passos do dia (u32), na resposta ao [LER_PASSOS]. */
        private const val B_PASSOS = 0x0956
        private const val B_HR_ALERT_THRESHOLD = 0x09A5
        /** Um aviso local do relógio: 3 bytes a 0, o aviso e o estado (1 ligado). */
        private const val B_LOCAL_NOTIFICATION = 0x09A8
        private const val AVISO_LEMBRETE_ATIVIDADE: Byte = 4
        private const val B_AUTENTICACAO = 0x09C2

        private const val TAG_NOTIFICACOES = 0x13
        private const val ID_UTILIZADOR = 123456
        private const val UNIDADE_DISTANCIA = 2
        private const val UNIDADE_RELOGIO = 4
        private const val KM = 24
        private const val H24 = 26
        /** A unidade 1 com o valor 19, como a app da Withings a manda (será o peso em kg). */
        private const val UNIDADE_PESO = 1
        private const val KG = 19
        /** O pulso, como a app da Withings o gravou a 13/12/2026. */
        private const val PULSO: Byte = 2
        private const val OBJETIVO_PASSOS = 15_000
        /** O mostrador dos passos tem [DIVISOES] divisões; cada notificação pendente conta duas. */
        private const val DIVISOES = 10
        private const val DIVISOES_POR_NOTIFICACAO = 2
        private const val FRACAO_MAXIMA = 0.95
        private const val OBJETIVO_SEM_PENDENTES = 999_999
        private const val INTERVALO_PASSOS_MS = 5 * 60_000L
        /**
         * Os ecrãs do relógio e o lugar de cada um: o dos treinos (0x89, do Gadgetbridge) e depois os que a app da
         * Withings gravou a 13/12/2026, pelo lugar (nomes do withouthings): data 6 e definições 17. Tirados a pedido a
         * 14/12/2026 para dar lugar aos personalizados (com 9 ecrãs o relógio reinicia): o do oxigénio (0x8B, lugar
         * 10), o da temperatura (0x14B, lugar 20), o dos passos (0x7F, lugar 1), o do ritmo (0x82, lugar 4) e o do
         * eletrocardiograma (0x8A, lugar 9).
         */
        private val ECRAS = listOf(0x89 to 0xB, 0x84 to 6, 0x97 to 0x11)
        /** A origem dos ecrãs do relógio; os personalizados da app da Withings têm outra, que vem do servidor. */
        private const val ORIGEM_DE_FABRICA = 1
        /** A origem dos ecrãs personalizados: outra que não a de fábrica (com 0 o relógio também aceita). */
        private const val ORIGEM_PROPRIA = 2
        /** Os identificadores dos ecrãs personalizados, fora dos de fábrica (0x7F a 0x14B). */
        private const val ECRA_CALDEIRA = 50
        private val ECRAS_NOTIFICACAO = listOf(51, 52, 53, 54, 55)
        /** Os ecrãs que a lista aceita: com 9 o relógio reinicia. */
        private const val MAXIMO_ECRAS = 8
        /** As mensagens dos ecrãs personalizados valem de uma hora antes até este tempo depois de mandadas. */
        private const val VALIDADE_ECRA_S = 365 * 24 * 3600
        /** Os estilos das duas linhas de um ecrã personalizado. */
        private const val ESTILO_LINHA_1: Byte = 1
        private const val ESTILO_LINHA_2: Byte = 2
        /** Os bytes de cada linha de um ecrã personalizado (a app da Withings corta as mensagens em 64). */
        private const val MAXIMO_LINHA_ECRA = 64
        /**
         * A chamada a fingir de [encontrar], como a app da Withings manda quando o telemóvel toca: a categoria ANCS de
         * chamada recebida e o identificador de app dela (sem o [SUFIXO_ICONES]), com o nome de quem liga e sem texto;
         * com outro identificador e texto, o relógio mostrou-a como uma notificação.
         */
        private const val CATEGORIA_CHAMADA = 1
        private const val CHAVE_CHAMADA = "swatchy:encontrar"
        private const val APP_CHAMADA = "dialerApp-ringing"
        private const val DURACAO_ENCONTRAR_MS = 30_000L
        /** Vibrar (CMD_VIBRATOR do dicionário da app da Withings): ligado e desligado em ms (u16) e as vezes (u8). */
        private const val VIBRAR = 0x09BA
        private const val B_VIBRAR = 0x09CF
        private const val VIBRAR_LIGADO_MS: Short = 1000
        private const val VIBRAR_DESLIGADO_MS: Short = 500
        private const val VIBRAR_VEZES: Byte = 2
        private const val INTERVALO_VIBRAR_MS = 3_000L
        /**
         * Os códigos das entradas das notificações na lista de treinos: ténis, pingue-pongue, squash, badminton,
         * musculação, ginástica, pilates e ioga, de interior (modo 1 e marcas 1 no Gadgetbridge, sem GPS).
         */
        private val CODIGOS_TREINO = listOf(12, 13, 14, 15, 16, 17, 19, 28)
        /** O código da entrada "Procurar telemóvel", no fim da lista de treinos: dança, também de interior. */
        private const val CODIGO_PROCURAR = 29
        /** O código da entrada "Aquecer caldeira", antes do "Procurar telemóvel": boxe, também de interior. */
        private const val CODIGO_AQUECER = 30
        /** As entradas da lista de treinos que o relógio aceita (WORKOUT_MODE_SCREEN_MAX_NUMBER da app da Withings). */
        private const val MAXIMO_ENTRADAS_TREINO = 8
        private const val MODO_SEM_GPS: Byte = 1
        private const val MARCAS_SEM_GPS: Short = 1
        private const val MAXIMO_NOME_TREINO = 32
        /** Os bytes de blocos por mensagem da lista de treinos (o Gadgetbridge deixa 4 para o fim). */
        private const val MAXIMO_TREINOS = 190
        /** A versão da app da Withings, como ela a diz ao relógio no PROBE (registo HCI de 13/12/2026). */
        private const val VERSAO_APP = 7010015

        private const val EVENTO_ADICIONADA = 0
        private const val EVENTO_REMOVIDA = 2
        /** Os dados ANCS vão em pedaços de 20 bytes, mesmo com MTU maior (como no Gadgetbridge). */
        private const val PEDACO_ANCS = 20

        /**
         * O fim do identificador da app que vai para o relógio (o atributo 0 do ANCS): o relógio guarda o ícone de cada
         * app e só o pede uma vez, por isso muda-se este número quando muda o desenho dos ícones ([desenhar]), para
         * os voltar a pedir. 2: 34×34 (não apareceu); 3: 22×24 até às bordas; 4: 28×28, o dos treinos (funciona);
         * 5: 32×32 (só o ícone, sem o texto); 6: de volta aos 28×28; 7: 30×30, o maior com o texto (13/12/2026).
         */
        private const val SUFIXO_ICONES = ":7"
        /**
         * O maior ícone de notificação que se manda ([icone]), experimentado a 13/12/2026: com 32×32 o relógio mostrou
         * o ícone sem o texto, e com o 34×34 que ele pede mostrou o ícone por omissão.
         */
        private const val LARGURA_ICONE = 30
        private const val ALTURA_ICONE = 30
        /** O lado a que se desenha um ícone antes de o cortar e reduzir ([desenhar]). */
        private const val LADO_GRANDE = 192
        private const val PAUSA_ARRANQUE_MS = 2_000L
        private const val PAUSA_VERTICAL_MS = 6_000L
        private const val PAUSA_HORA_MS = 8_000L
        private const val PAUSA_FIM_TREINO_MS = 5_000L
        private const val PAUSA_RELIGAR_MS = 1_500L
        private const val ESPERA_RESPOSTA_MS = 15_000L
        private const val ESPERA_PEDIDO_MS = 30_000L
        private const val INTERVALO_RECUPERACAO_MS = 180_000L
    }
}
