package org.ferrao.swatchy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager

/** Estado partilhado entre o serviço, o ouvinte das notificações e o ecrã. */
object Nucleo {
    var relogio: Relogio? = null
    /** Um relógio Withings, em vez do Fossil ([relogio]): só notificações. */
    var withings: Withings? = null
    var ouvinte: Ouvinte? = null
    var musica: Musica? = null
    var estado = "parado"
    private val principal = Handler(Looper.getMainLooper())
    val observadores = mutableSetOf<() -> Unit>()
    fun avisar() = principal.post { observadores.toList().forEach { it() } }

    /** Uma linha para o registo das apps, pelo relógio que estiver ligado. */
    fun registar(texto: String) {
        relogio?.registarNotificacao(texto) ?: withings?.registarNotificacao(texto)
    }

}

@SuppressLint("MissingPermission")
class Servico : Service(), Relogio.Eventos {
    private lateinit var defs: Definicoes
    private val principal = Handler(Looper.getMainLooper())
    private val campainha by lazy { Campainha(this) }
    private var aTocar = false

    private val horas = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            Nucleo.relogio?.acertarHora()
            Nucleo.withings?.acertarHora()
        }
    }

    /** O Bluetooth do telemóvel a desligar-se e a voltar: o relógio larga a ligação e liga-se de novo. */
    private val bluetooth = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_OFF -> { Nucleo.relogio?.bluetooth(false); Nucleo.withings?.bluetooth(false) }
                BluetoothAdapter.STATE_ON -> { Nucleo.relogio?.bluetooth(true); Nucleo.withings?.bluetooth(true) }
            }
        }
    }

    private val chamadas = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(estado: Int) {
            val r = Nucleo.relogio ?: return
            if (estado == TelephonyManager.CALL_STATE_RINGING) {
                aTocar = true
                // O nome vem da notificação da chamada; ela pode chegar um pouco depois do estado.
                principal.postDelayed({
                    if (aTocar) r.chamada(Nucleo.ouvinte?.quemLiga() ?: "Chamada", true)
                }, 700)
            } else if (aTocar) {
                aTocar = false
                r.chamada("", false)
            }
        }
    }

    private val sincronizacao = object : Runnable {
        override fun run() {
            Nucleo.relogio?.sincronizar()
            principal.postDelayed(this, 60 * 60_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        defs = Definicoes(this)
        defs.importarChaveExterna()
        defs.importarTokenHaExterno()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL, "Ligação ao relógio", NotificationManager.IMPORTANCE_MIN))
        startForeground(1, notificacao(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        val chave = defs.chave()
        val endereco = defs.endereco
        val adaptador = getSystemService(BluetoothManager::class.java).adapter
        val dispositivo = endereco?.let { adaptador.getRemoteDevice(it) }
        // O Fossil é o "Relógio" das definições; o Withings, o que a Swatchy emparelhou ([Definicoes.withings]), em
        // paralelo e só para notificações (não precisa da chave do Fossil).
        when {
            dispositivo == null -> estado("escolhe o relógio")
            chave == null -> estado("falta a chave do relógio")
            else -> {
                val r = Relogio(this, dispositivo, chave, defs, this)
                Nucleo.relogio = r
                r.iniciar()
                Nucleo.musica = Musica(this, r).also { it.iniciar() }
                if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                    getSystemService(TelephonyManager::class.java).registerTelephonyCallback(mainExecutor, chamadas)
                }
                principal.postDelayed(sincronizacao, 60 * 60_000L)
            }
        }
        defs.withings?.let { Nucleo.withings = Withings(this, adaptador.getRemoteDevice(it), defs, this).also { w ->
            w.iniciar()
        } }
        if (Nucleo.relogio != null || Nucleo.withings != null) {
            registerReceiver(horas, IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            })
            registerReceiver(bluetooth, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        principal.removeCallbacksAndMessages(null)
        Nucleo.musica?.parar()
        Nucleo.musica = null
        campainha.parar()
        Nucleo.relogio?.let {
            it.parar()
            runCatching { getSystemService(TelephonyManager::class.java).unregisterTelephonyCallback(chamadas) }
        }
        Nucleo.relogio = null
        Nucleo.withings?.parar()
        Nucleo.withings = null
        runCatching { unregisterReceiver(horas) }
        runCatching { unregisterReceiver(bluetooth) }
        estado("parado")
        super.onDestroy()
    }

    private fun notificacao(): Notification {
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, Principal::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_watch)
            .setContentTitle("Relógio: ${Nucleo.estado}")
            .setContentIntent(abrir)
            .setOngoing(true)
            .build()
    }

    // ---- Relogio.Eventos ----

    override fun estado(texto: String) {
        Nucleo.estado = texto
        getSystemService(NotificationManager::class.java).notify(1, notificacao())
        Nucleo.avisar()
    }

    override fun musica(comando: Int) { principal.post { Nucleo.musica?.comando(comando) } }

    override fun chamada(atender: Boolean) {
        principal.post {
            if (checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return@post
            val tm = getSystemService(TelecomManager::class.java)
            @Suppress("DEPRECATION")
            if (atender) tm.acceptRingingCall() else tm.endCall()
        }
    }

    override fun tocarTelemovel(ligar: Boolean) { principal.post { if (ligar) campainha.tocar() else campainha.parar() } }

    override fun atualizado() { Nucleo.avisar() }

    companion object {
        private const val CANAL = "ligacao"

        /** Sem a permissão de Bluetooth o serviço não pode ficar em primeiro plano: nem arranca. */
        fun arrancar(c: Context) {
            if (c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                c.startForegroundService(Intent(c, Servico::class.java))
            }
        }
        fun reiniciar(c: Context) {
            c.stopService(Intent(c, Servico::class.java))
            arrancar(c)
        }
    }
}

/** Acompanha o leitor de música ativo e cumpre os comandos que vêm do relógio. */
class Musica(private val contexto: Context, private val relogio: Relogio) {
    private val sessoes = contexto.getSystemService(MediaSessionManager::class.java)
    private val ouvinte = ComponentName(contexto, Ouvinte::class.java)
    private var controlador: MediaController? = null

    private val mudancas = MediaSessionManager.OnActiveSessionsChangedListener { lista -> escolher(lista) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(m: MediaMetadata?) = enviar()
        override fun onPlaybackStateChanged(s: PlaybackState?) = enviar()
    }

    fun iniciar() {
        try {
            sessoes.addOnActiveSessionsChangedListener(mudancas, ouvinte)
            escolher(sessoes.getActiveSessions(ouvinte))
        } catch (_: SecurityException) {
            // Sem acesso às notificações não há sessões; volta a tentar quando o ouvinte ligar.
        }
    }

    fun parar() {
        runCatching { sessoes.removeOnActiveSessionsChangedListener(mudancas) }
        controlador?.unregisterCallback(callback)
    }

    private fun escolher(lista: List<MediaController>?) {
        val novo = lista?.firstOrNull()
        if (novo?.sessionToken == controlador?.sessionToken) return
        controlador?.unregisterCallback(callback)
        controlador = novo
        novo?.registerCallback(callback)
        enviar()
    }

    private fun enviar() {
        val c = controlador ?: return
        val m = c.metadata
        relogio.musica(
            m?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "",
            m?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "",
            m?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "",
        )
        relogio.musicaATocar(c.playbackState?.state == PlaybackState.STATE_PLAYING)
    }

    fun comando(comando: Int) {
        val audio = contexto.getSystemService(AudioManager::class.java)
        val t = controlador?.transportControls
        when (comando) {
            Relogio.MUSICA_TOCAR_PAUSAR ->
                if (controlador?.playbackState?.state == PlaybackState.STATE_PLAYING) t?.pause() else t?.play()
            Relogio.MUSICA_SEGUINTE -> t?.skipToNext()
            Relogio.MUSICA_ANTERIOR -> t?.skipToPrevious()
            Relogio.MUSICA_MAIS_ALTO -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            Relogio.MUSICA_MAIS_BAIXO -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        }
    }
}

class Arranque : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) Servico.arrancar(c)
    }
}
