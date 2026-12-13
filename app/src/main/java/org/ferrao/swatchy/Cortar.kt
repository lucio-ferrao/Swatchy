package org.ferrao.swatchy

/** O que acaba um texto cortado. */
const val RETICENCIAS = "…"

/**
 * O maior começo de [s] que [cabe] com "…" no fim, cortado entre palavras, sem partir nenhuma ao meio. Só uma
 * primeira palavra que nem sozinha cabe se corta, letra a letra.
 */
fun cortarEntrePalavras(s: String, cabe: (String) -> Boolean): String {
    palavrasQueCabem(s, cabe)?.let { return it }
    var n = s.length
    while (n > 0 && !cabe(s.take(n).trimEnd() + RETICENCIAS)) n--
    return s.take(n).trimEnd() + RETICENCIAS
}

/** O maior começo de [s], só com palavras inteiras, que [cabe] com "…" no fim; null se nem a primeira couber. */
fun palavrasQueCabem(s: String, cabe: (String) -> Boolean): String? {
    for (i in s.indices.reversed()) {
        if (!s[i].isWhitespace()) continue
        val comeco = s.substring(0, i).trimEnd()
        if (comeco.isNotEmpty() && cabe(comeco + RETICENCIAS)) return comeco + RETICENCIAS
    }
    return null
}
