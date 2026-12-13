package org.ferrao.swatchy

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * Põe o telemóvel a tocar para o encontrar, a pedido da app do relógio (relogio/telemovelApp): o toque do telemóvel
 * (o dos alarmes, se não houver toque), em repetição, no som dos alarmes com o volume no máximo, para se ouvir mesmo em
 * silêncio. Pára com [parar] (o botão de cima no relógio) ou ao fim de [MAXIMO_MS], e o volume dos alarmes volta ao que estava.
 * Corre na thread principal.
 */
class Campainha(private val contexto: Context) {
    private val audio = contexto.getSystemService(AudioManager::class.java)
    private val principal = Handler(Looper.getMainLooper())
    private val pararSozinho = Runnable { parar() }
    private var toque: Ringtone? = null
    private var volumeAntes = 0

    fun tocar() {
        if (toque != null) return
        val uri = if (RingtoneManager.getActualDefaultRingtoneUri(contexto, RingtoneManager.TYPE_RINGTONE) != null)
            Settings.System.DEFAULT_RINGTONE_URI else Settings.System.DEFAULT_ALARM_ALERT_URI
        val t = RingtoneManager.getRingtone(contexto, uri) ?: run { Log.w(TAG, "sem toque"); return }
        t.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        t.isLooping = true
        volumeAntes = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        t.play()
        toque = t
        principal.postDelayed(pararSozinho, MAXIMO_MS)
        Log.i(TAG, "a tocar")
    }

    fun parar() {
        val t = toque ?: return
        principal.removeCallbacks(pararSozinho)
        t.stop()
        toque = null
        audio.setStreamVolume(AudioManager.STREAM_ALARM, volumeAntes, 0)
        Log.i(TAG, "parou")
    }

    companion object {
        private const val TAG = "Swatchy.Campainha"
        private const val MAXIMO_MS = 60_000L
    }
}
