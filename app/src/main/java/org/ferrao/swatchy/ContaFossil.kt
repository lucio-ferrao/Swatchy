package org.ferrao.swatchy

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * A conta Fossil, para a Swatchy ir buscar sozinha a chave do relógio ao servidor quando ele a recusa (um reset do
 * relógio troca-a; Relogio.chaveDoServidor) e, se o servidor ainda tiver a antiga, trocar uma nova com o relógio pelo
 * desafio da chave de fábrica ([aleatorioParaEmparelhar], [responderDesafio], [Negociacao]). Guarda o email e a
 * senha, esta cifrada com uma chave AES do Android Keystore ([ALIAS], que não sai do telemóvel), nas preferências
 * privadas da app. Os pedidos são os do ferramentas/chave_fossil.py (o procedimento do Gadgetbridge, no servidor
 * [SERVIDOR]) e os da app da Fossil para o desafio ([DISPOSITIVO]).
 */
class ContaFossil(contexto: Context) {
    private val prefs = contexto.getSharedPreferences("conta_fossil", Context.MODE_PRIVATE)

    val email: String? get() = prefs.getString("email", null)

    fun guardar(email: String, senha: String) {
        val cifra = Cipher.getInstance(CIFRA).apply { init(Cipher.ENCRYPT_MODE, chaveDoKeystore()) }
        val cifrada = cifra.doFinal(senha.toByteArray())
        prefs.edit()
            .putString("email", email.trim())
            .putString("iv", Base64.encodeToString(cifra.iv, Base64.NO_WRAP))
            .putString("senha", Base64.encodeToString(cifrada, Base64.NO_WRAP))
            .apply()
    }

    fun esquecer() = prefs.edit().clear().apply()

    /** O token da sessão, obtido uma vez por instância (uma troca de chave faz vários pedidos seguidos). */
    private var sessao: String? = null

    private fun token(): String = sessao ?: run {
        val email = email ?: throw IOException("sem conta Fossil")
        val r = pedido(SERVIDOR + "rpc/auth/login", JSONObject().put("email", email).put("password", senha()), null)
        r.optString("accessToken").ifEmpty { throw IOException("a Fossil não devolveu sessão") }
    }.also { sessao = it }

    /**
     * As chaves dos relógios da conta, pelo número de série (os primeiros 16 bytes do segredo, como no
     * chave_fossil.py). Espera pela rede: chamar fora da thread do relógio.
     */
    fun chaves(): Map<String, ByteArray> {
        val itens = pedido(SERVIDOR + "users/me/device-secret-keys", null, token()).getJSONArray("_items")
        return (0 until itens.length()).map { itens.getJSONObject(it) }
            .filter { it.optString("secretKey").isNotEmpty() }
            .associate { it.getString("id") to Base64.decode(it.getString("secretKey"), Base64.DEFAULT).copyOf(16) }
    }

    /**
     * O desafio da chave de fábrica do relógio [serie], que só o servidor sabe, como na app da Fossil
     * ([Negociacao]): os 8 bytes ao acaso para mandar ao relógio (`generate-pairing-key`).
     */
    fun aleatorioParaEmparelhar(serie: String): ByteArray {
        val r = pedido(DISPOSITIVO + "generate-pairing-key", JSONObject().put("serialNumber", serie), token())
        return Base64.decode(r.getString("randomKey"), Base64.DEFAULT)
            .also { if (it.size != 8) throw IOException("generate-pairing-key: ${it.size} bytes em vez de 8") }
    }

    /** A resposta (16 bytes) aos 16 que o relógio [serie] cifrou com a chave de fábrica (`swap-pairing-keys`). */
    fun responderDesafio(serie: String, cifrados: ByteArray): ByteArray {
        val corpo = JSONObject().put("serialNumber", serie).put("encryptedData",
            Base64.encodeToString(cifrados, Base64.NO_WRAP))
        val r = pedido(DISPOSITIVO + "swap-pairing-keys", corpo, token())
        return Base64.decode(r.getString("encryptedData"), Base64.DEFAULT)
            .also { if (it.size != 16) throw IOException("swap-pairing-keys: ${it.size} bytes em vez de 16") }
    }

    private fun senha(): String {
        val iv = prefs.getString("iv", null) ?: throw IOException("sem senha da conta Fossil")
        val cifrada = prefs.getString("senha", null) ?: throw IOException("sem senha da conta Fossil")
        val cifra = Cipher.getInstance(CIFRA).apply {
            init(Cipher.DECRYPT_MODE, chaveDoKeystore(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        }
        return String(cifra.doFinal(Base64.decode(cifrada, Base64.NO_WRAP)))
    }

    private fun pedido(endereco: String, corpo: JSONObject?, token: String?): JSONObject {
        val c = URL(endereco).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "okhttp/4.9.3")
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("locale", "pt_PT")
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            if (corpo != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.outputStream.use { it.write(corpo.toString().toByteArray()) }
            }
            if (c.responseCode !in 200..299) {
                throw IOException("${endereco.substringAfterLast('/')}: HTTP ${c.responseCode}")
            }
            return JSONObject(c.inputStream.bufferedReader().readText())
        } finally {
            c.disconnect()
        }
    }

    /** A chave AES do Keystore que cifra a senha, criada na primeira vez. */
    private fun chaveDoKeystore(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    companion object {
        private const val SERVIDOR = "https://api.fossil.linkplatforms.com/v2.1/"
        /** Os pedidos do desafio da chave de fábrica, no endereço que o WatchAuthenticator usa (2026). */
        private const val DISPOSITIVO = "https://api.fossil.linkplatforms.com/v2/rpc/device/"
        private const val ALIAS = "conta_fossil"
        private const val CIFRA = "AES/GCM/NoPadding"
    }
}
