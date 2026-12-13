package org.ferrao.swatchy

import android.graphics.Paint

/**
 * O ecrã da app das notificações no relógio (relogio/notificacoesApp/notificacoes_layout.json), com os ponteiros parados
 * nas 9 horas: o título numa linha em cima e o texto em linhas centradas, duas por cima da faixa dos ponteiros e três
 * por baixo, a 21 px, cada uma com a largura que o círculo lhe dá ([LARGURAS]). O texto que cabe em [GRANDES] vai em
 * letra grande, a 25 px: uma linha por cima dos ponteiros e duas por baixo. A faixa do meio, à direita do eixo, junto
 * ao botão do meio, é da ação ([botao]), encostada a um triângulo na beira que aponta para o botão. A Swatchy parte o
 * texto em linhas medindo com a letra do Android ao tamanho da do relógio; como a letra do relógio não se conhece, cada
 * linha conta só com [FOLGA] da largura.
 */
object EcraNotificacoes {
    private const val FOLGA = 0.92f
    private const val TITULO = 146f * FOLGA
    /** As linhas do texto, de cima para baixo: as larguras da disposição (#l0-#l4). */
    private val LARGURAS = floatArrayOf(188f, 210f, 210f, 188f, 150f).map { it * FOLGA }
    /** As linhas em letra grande (#g0-#g2). */
    private val GRANDES = floatArrayOf(210f, 200f, 160f).map { it * FOLGA }
    /**
     * As mesmas linhas na app de voz (relogio/vozSwatchyApp/voz_layout.json): as que chegam aos ícones dos botões de
     * cima e de baixo (#l0, #l3, #g0 e #g1) são mais estreitas.
     */
    private val LARGURAS_VOZ = floatArrayOf(160f, 210f, 210f, 160f, 150f).map { it * FOLGA }
    private val GRANDES_VOZ = floatArrayOf(160f, 160f, 160f).map { it * FOLGA }
    /** As duas linhas da ação, entre o eixo e o triângulo (#acao1 e #acao2 a 21 px, #acaoP1 e #acaoP2 a 17 px). */
    private val ACAO = List(2) { 90f * FOLGA }
    private val letra = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 21f }
    private val letraAcao = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 17f }
    private val letraGrande = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 25f }

    /** Como uma entrada vai para o ecrã: o título, as linhas do texto e se estas vão em letra grande. */
    data class NoEcra(val titulo: String, val linhas: List<String>, val grande: Boolean)

    /** Como o nome de um botão vai para o ecrã: as linhas e se vão em letra pequena. */
    data class Botao(val linhas: List<String>, val pequeno: Boolean)

    /** Se [titulo] cabe numa linha e [texto] nas linhas do ecrã. */
    fun cabe(titulo: String, texto: String) = letra.measureText(titulo) <= TITULO && linhas(texto, letra, LARGURAS) != null

    /**
     * [titulo] e [texto], este já partido nas linhas do ecrã, como cabem: em letra grande, se couber inteiro; senão a
     * 21 px, e o que não couber é cortado entre palavras e acaba em "…" ([cortarEntrePalavras]).
     */
    fun cortar(titulo: String, texto: String): NoEcra {
        val t = if (letra.measureText(titulo) <= TITULO) titulo
            else cortarEntrePalavras(titulo) { letra.measureText(it) <= TITULO }
        return partir(t, texto, LARGURAS, GRANDES)
    }

    /** [texto] nas linhas da app de voz, sem título, como em [cortar]. */
    fun cortarVoz(texto: String) = partir("", texto, LARGURAS_VOZ, GRANDES_VOZ)

    private fun partir(titulo: String, texto: String, larguras: List<Float>, grandes: List<Float>): NoEcra {
        linhas(texto, letraGrande, grandes)?.let { return NoEcra(titulo, it, true) }
        return NoEcra(titulo, linhas(texto, letra, larguras)
            ?: linhas(cortarEntrePalavras(texto) { linhas(it, letra, larguras) != null }, letra, larguras)!!, false)
    }

    /**
     * O nome de um botão da notificação nas duas linhas da ação: a 21 px se couber, senão a 17 px, cortado entre palavras
     * se nem assim couber.
     */
    fun botao(nome: String): Botao {
        linhas(nome, letra, ACAO)?.let { return Botao(it, false) }
        return Botao(linhas(nome, letraAcao, ACAO)
            ?: linhas(cortarEntrePalavras(nome) { linhas(it, letraAcao, ACAO) != null }, letraAcao, ACAO)!!, true)
    }

    /**
     * [texto] partido nas linhas com as [larguras], na [letra], quebrando nos espaços, ou null se não couber: cada linha
     * de [texto] (uma mensagem) começa numa linha nova.
     */
    private fun linhas(texto: String, letra: Paint, larguras: List<Float>): List<String>? {
        val linhas = ArrayList<String>()
        for (paragrafo in texto.split('\n')) {
            var resto = paragrafo.trim()
            do {
                val n = quebra(resto, larguras.getOrNull(linhas.size) ?: return null, letra)
                linhas.add(resto.take(n).trim())
                resto = resto.substring(n).trim()
            } while (resto.isNotEmpty())
        }
        return linhas
    }

    /** Quantos caracteres de [s] cabem em [largura] na [letra], partindo num espaço se houver um. */
    private fun quebra(s: String, largura: Float, letra: Paint): Int {
        val n = letra.breakText(s, true, largura, null)
        if (n >= s.length) return s.length
        val espaco = s.lastIndexOf(' ', n)
        return if (espaco > 0) espaco + 1 else maxOf(n, 1)
    }
}
