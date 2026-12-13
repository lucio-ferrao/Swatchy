package org.ferrao.swatchy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.Log
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Calendar

/**
 * Gera os mostradores .wapp para o Fossil Hybrid (formato do Gadgetbridge, FossilAppWriter).
 * Versão mínima: só o fundo, sem widgets digitais — os ponteiros são físicos.
 * O fundo é preto e, com notificações pendentes, leva o ícone de cada uma (o da barra de estado do telemóvel) com o nome
 * por fora, em arco junto à borda e fora dos ponteiros, a branco; os ícones vão ficando mais apagados à medida que as
 * notificações envelhecem, os nomes não. Com o telemóvel em "não incomodar" é branco, com os ícones e os nomes a preto.
 *
 * O fundo vai em 240×240 a 2 bits/píxel (raw) e a pré-visualização em 192×192 (RLE): 0 = preto, 3 = branco.
 * Reutiliza o motor e os layouts do Gadgetbridge em assets/fossil_hr/ (AGPL); o motor sai de relogio/mostrador.
 * No modo ao contrário (Definicoes.aoContrario) os ponteiros andam no sentido contrário: o motor põe-nos no simétrico
 * da hora, e o fundo espelha os ângulos tirados da hora (os ponteiros e o evento, [noMostrador]).
 */
object Mostrador {
    /** Os dois mostradores que o relógio guarda: troca-se entre eles e reescreve-se o que não está à vista. */
    val nomes = listOf("SwatchyFundo1", "SwatchyFundo2")
    private const val VERSAO: Short = 3
    private val HANDLE_APP = 0x15FE.toShort()

    /** O mostrador [nomes] no índice [i], com o [fundo] desenhado por [fundo] e os ponteiros [aoContrario] ou não. */
    fun wapp(contexto: Context, i: Int, fundo: Bitmap, aoContrario: Boolean): ByteArray {
        val nome = nomes[i]
        val code = linkedMapOf(nome to contexto.assets.open("fossil_hr/openSourceWatchface.bin").readBytes())
        val icons = linkedMapOf(
            "background.raw" to raw(fundo),
            "!preview.rle" to rle(Bitmap.createScaledBitmap(fundo, 192, 192, true)),
            "icTrophy" to contexto.assets.open("fossil_hr/icTrophy.rle").readBytes(),
            "icSemTelemovel" to contexto.assets.open("fossil_hr/icSemTelemovel.rle").readBytes(),
        )
        val layout = linkedMapOf(
            "complication_layout" to contexto.assets.open("fossil_hr/complication_layout.json").readBytes(),
            "image_layout" to contexto.assets.open("fossil_hr/image_layout.json").readBytes(),
            "menu_layout" to contexto.assets.open("fossil_hr/menu_layout.json").readBytes(),
            // o aviso que o mostrador desenha quando o Bluetooth cai (relogio/mostrador)
            "sem_telemovel_layout" to contexto.assets.open("fossil_hr/sem_telemovel_layout.json").readBytes(),
        )
        val displayName = linkedMapOf("display_name" to nome, "theme_class" to "complications")
        // o fundo é todo branco ou todo preto, e o canto fica sempre na cor dele
        val config = linkedMapOf("customWatchFace" to configuracao(aoContrario, fundo.getPixel(0, 0) == Color.WHITE))

        val filePart = ByteArrayOutputStream()
        val codeData = secoes(code, false)
        val iconsData = secoes(icons, false)
        val layoutData = secoes(layout, true)
        val nomeData = secoesTexto(displayName)
        val configData = secoesTexto(config)

        val offsetCode = 88
        val offsetIcons = offsetCode + codeData.size
        val offsetLayout = offsetIcons + iconsData.size
        val offsetNome = offsetLayout + layoutData.size
        val offsetConfig = offsetNome + nomeData.size
        val offsetFim = offsetConfig + configData.size

        filePart.write(0x1)                       // 1 = mostrador
        filePart.write(1); filePart.write(13)     // versão do mostrador "1.13" (HYBRIDHR_WATCHFACE_VERSION)
        filePart.write(0x0)
        for (v in intArrayOf(0, 0, offsetCode, offsetIcons, offsetLayout, offsetNome, offsetNome, offsetConfig, offsetFim))
            filePart.write(intLE(v))
        repeat(9) { filePart.write(intLE(0)) }
        filePart.write(codeData); filePart.write(iconsData); filePart.write(layoutData)
        filePart.write(nomeData); filePart.write(configData)

        return comCabecalho(HANDLE_APP, VERSAO, filePart.toByteArray())
    }

    /** Com [branco], o fundo é branco e o mostrador desenha os avisos invertidos. */
    private fun configuracao(aoContrario: Boolean, branco: Boolean): String {
        val fundo = JSONObject()
            .put("type", "image").put("name", "background.raw")
            .put("size", JSONObject().put("w", 240).put("h", 240))
            .put("pos", JSONObject().put("x", 120).put("y", 120))
        val config = JSONObject()
            .put("timeout_display_full", 60 * 60 * 1000)
            .put("timeout_display_partial", 15 * 60 * 1000)
            .put("wrist_flick_hands_relative", true)
            .put("wrist_flick_duration", 2200)
            .put("wrist_flick_move_hour", 360)
            .put("wrist_flick_move_minute", -360)
            .put("toggle_widgets_event", "")
            // toque longo do botão de cima: luz do ecrã (o mostrador imita um toque duplo; o toque duplo no vidro
            // acende-a sozinho)
            .put("toggle_backlight_event", "top_hold")
            .put("move_hands_event", "flick_away")
            .put("powersave_display", false)
            .put("powersave_hands", false)
            .put("light_up_on_notification", false)
            .put("hands_reversed", aoContrario)
            .put("fundo_branco", branco)
        return JSONObject()
            .put("layout", JSONArray().put(fundo))
            .put("config", config)
            .put("menu_structure", Menu.estrutura())
            .toString()
    }

    private const val LADO = 240
    private const val ICONE = 40          // lado de cada ícone
    private const val RAIO = 75           // do centro do mostrador ao centro de cada ícone
    private const val PASSO = 36.0        // graus entre dois ícones seguidos
    /**
     * Quantos ícones cabem no fundo: os das notificações mais recentes. Com mais, quase não cabem fora dos ponteiros
     * ([angulos]).
     */
    const val MAXIMO_ICONES = 6
    private const val MEIO_ICONE = 18.0   // meia largura de um ícone com o nome, em graus (os cantos de dentro do ícone)
    private const val MEIO_PONTEIRO = 6.0 // meia largura de um ponteiro, em graus, com folga
    private const val LETRA_NOME = 14f    // o nome por fora do ícone; encolhe até LETRA_NOME_MIN antes de ser cortado
    private const val LETRA_NOME_MIN = 12f
    private const val LARGURA_NOME = 58f  // ao longo do arco: assim não toca nos nomes dos ícones vizinhos
    /**
     * Raio da linha de base do nome, com as letras a crescer para a borda (também na metade de baixo): as maiúsculas
     * ficam a uns 9 px da borda do ecrã (120) e as letras a 2 px dos ícones.
     */
    private const val RAIO_NOME = 101f
    /** O nome do evento: um pouco mais pequeno do que o texto da app das notificações (21 px, EcraNotificacoes). */
    private const val LETRA_EVENTO = 19f
    /** No raio da hora de início, o nome vai deste raio (fora do eixo, raio ~11) até este (antes das letras da borda). */
    private const val EIXO_EVENTO = 18f
    private const val FIM_RAIO_EVENTO = 92f
    /** Quando nada do nome vai na borda, o raio vai até aqui (para um nome de 8 letras caber a 21 px). */
    private const val FIM_RAIO_SOZINHO = 112f
    /**
     * A linha de base do que do nome vai na borda, com as letras a crescer para a borda (também na metade de baixo): os
     * acentos ficam a uns 3 px dela.
     */
    private const val RAIO_EVENTO = 97f
    /** Na borda, o nome começa a esta distância (px) da linha do início, medida neste raio, o do meio da borda. */
    private const val ESQUINA_EVENTO = 8f
    private const val RAIO_BORDA = 104f
    /** O evento ocupa, no máximo, este arco (graus), para a borda não chegar à linha do início. */
    private const val VARRIMENTO_MAXIMO = 330.0
    /** O arco de um evento para estes graus antes da linha de outro (~14 px junto à borda). */
    private const val FOLGA_EVENTOS = 8.0
    /**
     * Eventos que começam a menos destes graus uns dos outros (20 min) vão numa só linha, com os nomes lado a lado
     * ([nomesLadoALado]): mais perto, o nome do seguinte, mesmo na [LETRA_NOME_MIN], começaria tão longe do eixo
     * ([inicioDosNomes]) que já não sobrava lugar para ele.
     */
    private const val JUNTAR_EVENTOS = 10.0
    /** Meia altura das letras de um nome no raio, com folga, em fração da letra (mais 1 px). */
    private const val MEIA_ALTURA = 0.5f
    /** A distância entre os nomes lado a lado, em fração da letra. */
    private const val ENTRE_LINHAS = 1.15f
    /** O nome de um evento nunca começa além deste raio, para sobrar lugar para ele até [FIM_RAIO_SOZINHO]. */
    private const val INICIO_MAXIMO = 82f
    /** Idades a partir das quais o ícone e o nome de uma notificação passam ao tom seguinte de [TONS]. */
    private val LIMIARES = longArrayOf(15 * 60_000L, 60 * 60_000L)
    /** Os tons no fundo preto (no branco, o contrário): branco, cinzento claro e escuro, os níveis 3, 2 e 1 do relógio. */
    private val TONS = intArrayOf(255, 170, 85)
    private const val TAG = "Swatchy.Mostrador"
    /**
     * Os 4 cinzentos do ecrã na pré-visualização: o preto do ecrã nos desenhos da app da Fossil (#262626), um branco
     * mais escuro do que o dela (#DCDCDC), e os dois do meio entre eles.
     */
    val NO_ECRA = intArrayOf(0x26, 0x63, 0x9F, 0xDC)

    /**
     * O fundo: preto ou branco e, na cor contrária, um ícone por notificação pendente ([pendentes], da mais recente
     * para a mais antiga; o ícone da barra de estado) com o nome por fora, em arco junto à borda, os dois sempre com o
     * topo para a borda e a base para o centro (na metade de baixo ficam de cabeça para baixo).
     * Os ícones vão lado a lado num arco, da mais recente para a mais antiga no sentido dos ponteiros, centrado nas 12
     * horas e a passar por cima dos ponteiros de [agora] ([angulos]); sem [fugirAosPonteiros] ficam só centrados nas 12
     * horas, que é o desenho que diz se o fundo mudou (Relogio.enviarFundo). O centro fica livre para o eixo. Cada ícone
     * vai num tom pela idade em [agora] ([tom]); o nome vai sempre no tom pleno. Um ícone que não se consiga carregar fica
     * de fora, e o nome fica no lugar dele.
     * Com [eventos] (pela ordem do início), o nome de cada um do eixo para a borda e ao longo dela até à hora do fim
     * ([nomeDoEvento]; os que começam quase ao mesmo tempo, lado a lado, [nomesLadoALado]; os arcos de [grupos]), por
     * cima de tudo; os ícones fogem aos arcos como aos ponteiros. Com [aoContrario], os ângulos da hora vão espelhados.
     */
    fun fundo(
        contexto: Context, pendentes: List<Ouvinte.Pendente>, eventos: List<Keyarchy.Evento>, branco: Boolean,
        agora: Long, aoContrario: Boolean, fugirAosPonteiros: Boolean = true,
    ): Bitmap {
        val sentido = if (aoContrario) -1.0 else 1.0
        val grupos = grupos(eventos)
        val b = Bitmap.createBitmap(LADO, LADO, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(if (branco) Color.WHITE else Color.BLACK)
        val letra = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        val angulos = if (fugirAosPonteiros) angulos(pendentes.size, agora, grupos, sentido)
        else centrados(pendentes.size)
        for ((i, p) in pendentes.withIndex()) {
            val graus = norma(angulos[i])
            val angulo = Math.toRadians(graus)
            val x = LADO / 2 + RAIO * sin(angulo)
            val y = LADO / 2 - RAIO * cos(angulo)
            val tinta = tom(agora - p.quando, branco)
            // O ícone roda como o nome, com o topo para a borda.
            runCatching { p.icone?.loadDrawable(contexto) }.onFailure { Log.w(TAG, "ícone por carregar: $it") }
                .getOrNull()?.mutate()?.run {
                    setTint(tinta)
                    setBounds(x.roundToInt() - ICONE / 2, y.roundToInt() - ICONE / 2, x.roundToInt() + ICONE / 2, y.roundToInt() + ICONE / 2)
                    c.save()
                    c.rotate(graus.toFloat(), x.toFloat(), y.toFloat())
                    draw(c)
                    c.restore()
                }
            val nome = aMedida(letra, p.nome.replace(Regex("\\s+"), " ").trim())
            if (nome.isEmpty()) continue
            letra.color = if (branco) Color.BLACK else Color.WHITE
            // Meia volta centrada no ícone (ângulos do Android: 0 nas 3 horas), no sentido dos ponteiros, com as letras
            // para a borda; o nome vai centrado nela.
            val arco = Path().apply { addArc(oval(RAIO_NOME), (graus - 180).toFloat(), 180f) }
            c.drawTextOnPath(nome, arco, 0f, 0f, letra)
        }
        for ((i, g) in grupos.withIndex()) {
            if (g.eventos.size == 1) nomeDoEvento(c, g, grupos.take(i), branco, sentido)
            else nomesLadoALado(c, g, grupos.take(i), branco, sentido)
        }
        return b
    }

    /**
     * O nome do evento de [g] como um ponteiro que continua pela borda, no tom pleno ([repartir]): as palavras que
     * cabem no raio onde fica o ponteiro das horas no início (lê-se do eixo para fora na metade direita, de fora para o
     * eixo na esquerda, com a linha a passar pelo meio das letras; a partir de [inicioDosNomes], mais longe do eixo se
     * um dos grupos [antes] começar perto) e as seguintes junto à borda, a partir da esquina, com o topo das letras para
     * a borda como os nomes das notificações (também na metade de baixo), ao longo do arco do grupo
     * ([grupos]). Quando nada vai na borda, o raio vai até [FIM_RAIO_SOZINHO]. A [LETRA_EVENTO], ou mais pequena só se
     * for preciso para a primeira palavra (com "…", se não for sozinha) caber. Com o [sentido] -1 (modo ao contrário),
     * o arco vai da hora do início para trás.
     */
    private fun nomeDoEvento(c: Canvas, g: Grupo, antes: List<Grupo>, branco: Boolean, sentido: Double) {
        val evento = g.eventos.first()
        val varrimento = g.varrimento
        val inicio = noMostrador(g.inicio, sentido)
        val fim = inicio + sentido * varrimento
        val esquina = inicio + sentido * Math.toDegrees((ESQUINA_EVENTO / RAIO_BORDA).toDouble())
        // o arco da borda no sentido dos ponteiros, de [de] a [ate]: a esquina é o começo (o fim no modo ao contrário)
        val de = minOf(esquina, fim)
        val ate = maxOf(esquina, fim)
        val letra = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (branco) Color.BLACK else Color.WHITE }
        val titulo = evento.titulo.replace(Regex("\\s+"), " ").trim()
        fun eixo() = inicioDosNomes(g, antes, letra.textSize)
        // com nada na borda, o raio vai até ao fim; senão, deixa lugar às letras da borda
        fun tentar() = repartir(letra, titulo, esquina, fim, sentido, FIM_RAIO_SOZINHO - eixo())
            ?.takeIf { it.naBorda.isEmpty() }
            ?: repartir(letra, titulo, esquina, fim, sentido, FIM_RAIO_EVENTO - eixo())
        letra.textSize = LETRA_EVENTO
        var nome = tentar()
        while (nome == null && letra.textSize > LETRA_NOME_MIN) {
            letra.textSize -= 1f
            nome = tentar()
        }
        val (noRaio, naBorda) = nome
            ?: Reparticao(cortarEntrePalavras(titulo) { letra.measureText(it) <= FIM_RAIO_SOZINHO - eixo() }, "")
        val fimRaio = if (naBorda.isEmpty()) FIM_RAIO_SOZINHO else FIM_RAIO_EVENTO
        // o raio: na metade esquerda, de fora para o eixo, para as letras ficarem de pé
        val esquerda = norma(inicio) < 0
        val eixo = eixo()
        val raio = Path().apply {
            val (de, para) = if (esquerda) fimRaio to eixo else eixo to fimRaio
            moveTo(x(de, inicio), y(de, inicio))
            lineTo(x(para, inicio), y(para, inicio))
        }
        val w = letra.measureText(noRaio)
        val deRaio = if (esquerda) fimRaio - eixo - w else 0f
        c.drawTextOnPath(noRaio, raio, deRaio, -(letra.ascent() + letra.descent()) / 2, letra)
        if (naBorda.isNotEmpty()) {
            // no sentido dos ponteiros (os ângulos do Android começam nas 3 horas), com as letras para a borda
            val borda = Path().apply { addArc(oval(RAIO_EVENTO), (de - 90).toFloat(), (ate - de).toFloat()) }
            val wb = letra.measureText(naBorda)
            // o texto encosta à esquina: no começo do caminho, ou no fim dele no modo ao contrário
            val deBorda = if (sentido > 0) 0f else PathMeasure(borda, false).length - wb
            c.drawTextOnPath(naBorda, borda, deBorda, 0f, letra)
        }
    }

    /**
     * Os nomes dos eventos de [g] (que começam quase ao mesmo tempo) lado a lado, paralelos à linha da hora do início,
     * o primeiro do lado de cima das letras, só no raio (de [inicioDosNomes] até [FIM_RAIO_SOZINHO]; o que não couber
     * leva "…"), todos na mesma letra: a [LETRA_EVENTO], ou mais pequena se for preciso para a primeira palavra de cada
     * um caber.
     */
    private fun nomesLadoALado(c: Canvas, g: Grupo, antes: List<Grupo>, branco: Boolean, sentido: Double) {
        val inicio = noMostrador(g.inicio, sentido)
        val letra = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (branco) Color.BLACK else Color.WHITE
            textSize = LETRA_EVENTO
        }
        val titulos = g.eventos.map { it.titulo.replace(Regex("\\s+"), " ").trim() }
        fun cabe(s: String) = letra.measureText(s) <= FIM_RAIO_SOZINHO - inicioDosNomes(g, antes, letra.textSize)
        while (letra.textSize > LETRA_NOME_MIN && !titulos.all { cabe(it) || palavrasQueCabem(it, ::cabe) != null }) {
            letra.textSize -= 1f
        }
        val eixo = inicioDosNomes(g, antes, letra.textSize)
        // na metade esquerda, de fora para o eixo, para as letras ficarem de pé
        val esquerda = norma(inicio) < 0
        for ((k, titulo) in titulos.withIndex()) {
            val nome = if (cabe(titulo)) titulo else cortarEntrePalavras(titulo, ::cabe)
            // paralela à linha da hora, desviada para um lado (para o dos ponteiros com o desvio positivo); o primeiro
            // nome fica do lado de cima das letras, que na metade esquerda é o outro
            val desvio = (k - (titulos.size - 1) / 2f) * ENTRE_LINHAS * letra.textSize * (if (esquerda) -1 else 1)
            val dx = (cos(Math.toRadians(inicio)) * desvio).toFloat()
            val dy = (sin(Math.toRadians(inicio)) * desvio).toFloat()
            val linha = Path().apply {
                val (de, para) = if (esquerda) FIM_RAIO_SOZINHO to eixo else eixo to FIM_RAIO_SOZINHO
                moveTo(x(de, inicio) + dx, y(de, inicio) + dy)
                lineTo(x(para, inicio) + dx, y(para, inicio) + dy)
            }
            val w = letra.measureText(nome)
            val deLinha = if (esquerda) FIM_RAIO_SOZINHO - eixo - w else 0f
            c.drawTextOnPath(nome, linha, deLinha, -(letra.ascent() + letra.descent()) / 2, letra)
        }
    }

    /** Os eventos que começam quase ao mesmo tempo ([JUNTAR_EVENTOS]), com o [varrimento] (graus) do arco deles. */
    private class Grupo(val eventos: List<Keyarchy.Evento>, val varrimento: Double) {
        /** A hora do início do primeiro, em graus das 12 horas no sentido dos ponteiros. */
        val inicio get() = grausDaHora(eventos.first().inicio)
    }

    /**
     * Os [eventos] (pela ordem do início) em grupos: os que começam a menos de [JUNTAR_EVENTOS] do primeiro de um grupo
     * entram nele. O arco de cada grupo vai até à hora do fim mais tardia (0,5° por minuto, no máximo
     * [VARRIMENTO_MAXIMO]), mas para [FOLGA_EVENTOS] antes da linha de outro grupo.
     */
    private fun grupos(eventos: List<Keyarchy.Evento>): List<Grupo> {
        val juntos = ArrayList<MutableList<Keyarchy.Evento>>()
        for (e in eventos) {
            val ultimo = juntos.lastOrNull()
            val perto = ultimo != null &&
                abs(norma(grausDaHora(e.inicio) - grausDaHora(ultimo.first().inicio))) < JUNTAR_EVENTOS
            if (perto) {
                ultimo!! += e
            } else {
                juntos += mutableListOf(e)
            }
        }
        return juntos.map { g ->
            val a = grausDaHora(g.first().inicio)
            // até à linha de cada um dos outros, no sentido dos ponteiros
            val outros = juntos.filter { it !== g }.map { ((grausDaHora(it.first().inicio) - a) % 360 + 360) % 360 }
            val ate = (outros.map { it - FOLGA_EVENTOS } + (g.maxOf { it.fim } - g.first().inicio) / 120_000.0 +
                VARRIMENTO_MAXIMO).min()
            Grupo(g, ate.coerceAtLeast(0.0))
        }
    }

    /** Meia largura (px) da faixa dos nomes de [g] com letra de [t] px: um nome, ou vários lado a lado. */
    private fun meiaFaixa(g: Grupo, t: Float) = ((g.eventos.size - 1) / 2f * ENTRE_LINHAS + MEIA_ALTURA) * t + 1

    /**
     * Onde (raio, px) começam os nomes de [g] com letra de [t] px: a [EIXO_EVENTO], ou mais longe, onde a faixa deles
     * já não toca na de nenhum dos grupos [antes] (as linhas juntam-se no eixo; a distância entre duas no raio r é
     * 2r·sen(Δ/2)); nunca além de [INICIO_MAXIMO].
     */
    private fun inicioDosNomes(g: Grupo, antes: List<Grupo>, t: Float): Float = (antes.map { o ->
        val meioAngulo = Math.toRadians(abs(norma(o.inicio - g.inicio)) / 2)
        ((meiaFaixa(g, t) + meiaFaixa(o, t)) / (2 * sin(meioAngulo))).toFloat()
    } + EIXO_EVENTO).max().coerceAtMost(INICIO_MAXIMO)

    /** O nome de um evento repartido: o que vai no raio e o que vai na borda. */
    private data class Reparticao(val noRaio: String, val naBorda: String)

    /**
     * [titulo] repartido ao tamanho de [letra]: no raio, com [comprimento] px, as palavras que lá cabem; na borda, entre a
     * [esquina] e o [fim] (graus, no [sentido] do arco), as seguintes, ou as que delas cabem com "…"
     * ([palavrasQueCabem]); se nenhuma couber lá, o raio acaba em "…". Null se nem a primeira palavra (com o "…", se
     * for preciso) couber no raio.
     */
    private fun repartir(
        letra: Paint, titulo: String, esquina: Double, fim: Double, sentido: Double, comprimento: Float,
    ): Reparticao? {
        val palavras = titulo.split(' ')
        var k = 1
        while (k < palavras.size && letra.measureText(palavras.take(k + 1).joinToString(" ")) <= comprimento) k++
        val noRaio = palavras.take(k).joinToString(" ")
        val resto = palavras.drop(k).joinToString(" ")
        if (letra.measureText(noRaio) > comprimento) return null
        if (resto.isEmpty()) return Reparticao(noRaio, "")
        val livre = (Math.toRadians(sentido * (fim - esquina)) * RAIO_EVENTO).toFloat()
        if (letra.measureText(resto) <= livre) return Reparticao(noRaio, resto)
        palavrasQueCabem(resto) { letra.measureText(it) <= livre }?.let { return Reparticao(noRaio, it) }
        return palavrasQueCabem(titulo) { letra.measureText(it) <= comprimento }?.let { Reparticao(it, "") }
    }

    private fun x(raio: Float, graus: Double) = (LADO / 2 + raio * sin(Math.toRadians(graus))).toFloat()
    private fun y(raio: Float, graus: Double) = (LADO / 2 - raio * cos(Math.toRadians(graus))).toFloat()
    private fun oval(r: Float) = RectF(LADO / 2f - r, LADO / 2f - r, LADO / 2f + r, LADO / 2f + r)

    /** Um ângulo da hora ([graus] das 12 horas no sentido dos ponteiros) no mostrador: espelhado com o [sentido] -1. */
    private fun noMostrador(graus: Double, sentido: Double) = sentido * graus

    /** Onde o ponteiro das horas está à hora [ms]: graus das 12 horas, no sentido dos ponteiros. */
    private fun grausDaHora(ms: Long): Double {
        val hora = Calendar.getInstance().apply { timeInMillis = ms }
        return 30 * (hora.get(Calendar.HOUR) + hora.get(Calendar.MINUTE) / 60.0)
    }

    /** A cor de uma notificação com [idade] (ms): [TONS] pelo número de [LIMIARES] passados, ao contrário no fundo branco. */
    private fun tom(idade: Long, branco: Boolean): Int {
        val v = TONS[LIMIARES.count { idade >= it }]
        val g = if (branco) 255 - v else v
        return Color.rgb(g, g, g)
    }

    /** Quando uma das [pendentes] muda de tom e o fundo tem de ser redesenhado; null se nenhuma muda mais. */
    fun proximaMudanca(pendentes: List<Ouvinte.Pendente>, agora: Long): Long? =
        pendentes.flatMap { p -> LIMIARES.map { p.quando + it } }.filter { it > agora }.minOrNull()

    /**
     * Os ângulos dos [n] ícones (graus das 12 horas, no sentido dos ponteiros): lado a lado, a [PASSO] uns dos outros, e
     * os que cairiam debaixo de um ponteiro na hora de [agora] passam para lá dele ([colocar]); de todos os começos
     * possíveis, o que deixa o ícone mais afastado mais perto das 12 horas e, a seguir, o arco mais centrado. Sem
     * ponteiros no caminho fica centrado nas 12 horas. Se não couberem fora dos dois, fogem só ao dos minutos, que tapa
     * ícones e nomes (o das horas só chega ao meio dos ícones). Os ponteiros podem passar por cima depois. O arco de
     * cada grupo de eventos ([grupos], [nomeDoEvento]), da linha do início ao fim do arco, conta sempre como um
     * ponteiro largo (mais largo com nomes lado a lado). Com o [sentido] -1 (modo ao contrário), os ponteiros e os
     * arcos vão espelhados.
     */
    private fun angulos(n: Int, agora: Long, grupos: List<Grupo>, sentido: Double): List<Double> {
        if (n == 0) return emptyList()
        val hora = Calendar.getInstance().apply { timeInMillis = agora }
        val minutos = hora.get(Calendar.MINUTE) + hora.get(Calendar.SECOND) / 60.0
        val ponteiroMinutos = noMostrador(6 * minutos, sentido)
        val ponteiroHoras = noMostrador(30 * (hora.get(Calendar.HOUR) + minutos / 60), sentido)
        val arco = grupos.map {
            val faixa = Math.toDegrees(((it.eventos.size - 1) / 2.0 * ENTRE_LINHAS * LETRA_EVENTO) / RAIO)
            noMostrador(it.inicio + it.varrimento / 2, sentido) to it.varrimento / 2 + MEIO_PONTEIRO + faixa
        }
        fun melhor(ponteiros: List<Double>) = (-180 until 180)
            .mapNotNull { colocar(n, it.toDouble(), ponteiros.map { p -> p to MEIO_PONTEIRO } + arco) }
            .minWithOrNull(compareBy({ a -> a.maxOf { abs(norma(it)) } }, { a -> abs(norma(a.first()) + norma(a.last())) }))
        return melhor(listOf(ponteiroMinutos, ponteiroHoras)) ?: melhor(listOf(ponteiroMinutos)) ?: centrados(n)
    }

    /** Os ângulos dos [n] ícones lado a lado, a [PASSO] uns dos outros, centrados nas 12 horas. */
    private fun centrados(n: Int) = List(n) { PASSO * (it - (n - 1) / 2.0) }

    /**
     * [n] ícones a partir de [inicio], cada um a [PASSO] do anterior e empurrado para lá do obstáculo que o tape (os
     * [obstaculos] são o ângulo do meio e a meia largura; meio grau de folga); null se não couberem numa volta, ou se
     * os obstáculos a taparem toda (um evento muito comprido: sem isto, o ícone era empurrado para sempre e a thread do
     * relógio ficou presa, 11/12/2026).
     */
    private fun colocar(n: Int, inicio: Double, obstaculos: List<Pair<Double, Double>>): List<Double>? {
        val angulos = ArrayList<Double>()
        var x = inicio
        repeat(n) {
            if (angulos.isNotEmpty()) x = angulos.last() + PASSO
            val partida = x
            var tapado = true
            while (tapado) {
                tapado = false
                for ((p, meio) in obstaculos) {
                    val d = norma(x - p)
                    if (abs(d) < MEIO_ICONE + meio) { x += MEIO_ICONE + meio - d + 0.5; tapado = true }
                }
                if (x - partida >= 360) return null
            }
            angulos.add(x)
        }
        return angulos.takeIf { it.last() - it.first() <= 360 - PASSO }
    }

    /** [graus] entre -180 e 180. */
    private fun norma(graus: Double) = ((graus + 180) % 360 + 360) % 360 - 180

    /**
     * [nome] à medida de [LARGURA_NOME]: a letra encolhe de [LETRA_NOME] até [LETRA_NOME_MIN] e, se ainda não couber,
     * corta-se entre palavras com "…" ([cortarEntrePalavras]).
     */
    private fun aMedida(letra: Paint, nome: String): String {
        letra.textSize = LETRA_NOME
        while (letra.measureText(nome) > LARGURA_NOME && letra.textSize > LETRA_NOME_MIN) letra.textSize -= 1f
        if (letra.measureText(nome) <= LARGURA_NOME) return nome
        return cortarEntrePalavras(nome) { letra.measureText(it) <= LARGURA_NOME }
    }

    /**
     * [fundo] como o ecrã do relógio o mostra, com os seus 4 cinzentos ([cinza]) nas cores de [NO_ECRA]: a
     * pré-visualização da Swatchy.
     */
    fun noEcra(fundo: Bitmap): Bitmap {
        val px = pixeis(fundo)
        for (i in px.indices) { val g = NO_ECRA[cinza(px[i])]; px[i] = Color.rgb(g, g, g) }
        return Bitmap.createBitmap(px, fundo.width, fundo.height, Bitmap.Config.ARGB_8888)
    }

    /** Cinzento de 2 bits (0 preto … 3 branco) de um píxel opaco. */
    private fun cinza(p: Int) = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000 shr 6

    private fun pixeis(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    /** Fundo raw: 4 píxeis por byte, o primeiro nos bits altos, e do último píxel para o primeiro (como o Gadgetbridge). */
    private fun raw(b: Bitmap): ByteArray {
        val px = pixeis(b)
        val out = ByteArray(px.size / 4)
        for (i in px.indices) {
            val j = px.size - 1 - i
            out[j / 4] = (out[j / 4].toInt() or (cinza(px[i]) shl (6 - j % 4 * 2))).toByte()
        }
        return out
    }

    /** Pré-visualização: cabeçalho (altura, largura), pares (contagem até 255, cinzento), FF FF. */
    private fun rle(b: Bitmap): ByteArray {
        val px = pixeis(b)
        val out = ByteArrayOutputStream()
        out.write(b.height); out.write(b.width)
        var i = 0
        while (i < px.size) {
            val v = cinza(px[i])
            var n = 1
            while (i + n < px.size && n < 255 && cinza(px[i + n]) == v) n++
            out.write(n); out.write(v)
            i += n
        }
        out.write(0xFF); out.write(0xFF)
        return out.toByteArray()
    }

    /** Secção de ficheiros: nome com comprimento e terminador, tamanho, conteúdo (+ nulo se [comNulo]). */
    private fun secoes(mapa: Map<String, ByteArray>, comNulo: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        for ((nome, dados) in mapa) {
            out.write(nome.length + 1)
            out.write(nome.toByteArray()); out.write(0)
            val tam = dados.size + if (comNulo) 1 else 0
            out.write(shortLE(tam.toShort()))
            out.write(dados)
            if (comNulo) out.write(0)
        }
        return out.toByteArray()
    }

    private fun secoesTexto(mapa: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((nome, valor) in mapa) {
            out.write(nome.length + 1)
            out.write(nome.toByteArray()); out.write(0)
            val v = valor.toByteArray()
            out.write(shortLE((v.size + 1).toShort()))
            out.write(v); out.write(0)
        }
        return out.toByteArray()
    }

    private fun intLE(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte())
    private fun shortLE(n: Short) = byteArrayOf(n.toInt().toByte(), (n.toInt() shr 8).toByte())
}
