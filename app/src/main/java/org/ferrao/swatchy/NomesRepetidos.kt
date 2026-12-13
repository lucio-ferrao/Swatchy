package org.ferrao.swatchy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.provider.ContactsContract
import android.util.Log
import java.text.Normalizer

/**
 * Os primeiros nomes que mais de um contacto tem ("Ana Costa" e "Ana Lopes"): quem tem um deles leva o começo do nome
 * seguinte ([curto]). Lêem-se dos contactos na primeira vez e outra vez quando eles mudam; sem acesso aos contactos
 * não há nenhum. O Keyarchy tem a mesma regra (RepeatedFirstNames), para o nome que dá à Swatchy e ao always-on.
 */
object NomesRepetidos {
    /** Por primeiro nome repetido ([chave]), o nome seguinte ([seguinte], também pela [chave]) de cada contacto. */
    private var repetidos: Map<String, List<String>>? = null
    private var observador: ContentObserver? = null

    /**
     * O primeiro nome de [nome] ("Ana Costa" → "Ana") ou, se for de mais de um contacto, com o começo do nome seguinte,
     * sem ponto: as letras que bastam para nenhum outro contacto com o mesmo primeiro nome ter o seguinte a começar
     * assim ("Ana Lopes" → "Ana Lo" com uma "Ana Lima" nos contactos, "Ana C" se mais nenhuma tiver C), ou o
     * nome seguinte inteiro se nem ele bastar.
     */
    fun curto(contexto: Context, nome: String): String {
        val palavras = nome.trim().split(Regex("\\s+"))
        val primeiro = palavras[0]
        val outros = repetidos(contexto)[chave(primeiro)] ?: return primeiro
        val seguinte = seguinte(palavras) ?: return primeiro
        val meu = chave(seguinte)
        val diferentes = outros.filter { it != meu }
        val letras = (1..meu.length).firstOrNull { n -> diferentes.none { it.startsWith(meu.take(n)) } } ?: meu.length
        return "$primeiro ${seguinte[0].uppercaseChar()}${seguinte.substring(1).take(letras - 1)}"
    }

    /** O nome a seguir ao primeiro, sem as partículas ("de", "da"…); null se não houver. */
    private fun seguinte(palavras: List<String>) =
        palavras.drop(1).firstOrNull { it.lowercase() !in PARTICULAS && it[0].isLetter() }

    @Synchronized
    private fun repetidos(contexto: Context): Map<String, List<String>> {
        repetidos?.let { return it }
        if (contexto.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyMap()
        }
        val app = contexto.applicationContext
        if (observador == null) observador = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = synchronized(this@NomesRepetidos) { repetidos = null }
        }.also { app.contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, it) }
        val porNome = HashMap<String, MutableList<String?>>()
        try {
            app.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val palavras = c.getString(0)?.trim()?.split(Regex("\\s+")) ?: continue
                    if (palavras[0].none { it.isLetter() }) continue
                    porNome.getOrPut(chave(palavras[0])) { ArrayList() } += seguinte(palavras)?.let(::chave)
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "contactos por ler", e)
            return emptyMap()
        }
        return porNome.filterValues { it.size > 1 }.mapValues { (_, l) -> l.filterNotNull() }.also { repetidos = it }
    }

    /** Para comparar: em minúsculas e sem acentos ("João" e "Joao" são o mesmo nome). */
    private fun chave(nome: String) =
        Normalizer.normalize(nome.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")

    private val PARTICULAS = setOf("de", "da", "do", "das", "dos", "e")
    private const val TAG = "Swatchy.Nomes"
}
