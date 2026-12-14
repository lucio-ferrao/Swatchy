package org.ferrao.swatchy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.util.Log
import java.util.UUID

/**
 * Ligação GATT com uma operação de cada vez (o Android não aceita duas em simultâneo).
 * Tudo corre na thread do [handler]: as chamadas do Android são reencaminhadas para lá.
 */
@SuppressLint("MissingPermission")
class Gatt(
    private val contexto: Context,
    private val dispositivo: BluetoothDevice,
    private val handler: Handler,
    private val ouvinte: Ouvinte,
) {
    interface Ouvinte {
        fun ligado()
        fun desligado()
        fun lido(uuid: UUID, valor: ByteArray)
        fun mudou(uuid: UUID, valor: ByteArray)
        fun mtu(mtu: Int)
        fun escritaFalhou(uuid: UUID)
    }

    private sealed class Op {
        class Escrever(val uuid: UUID, val valor: ByteArray, val semResposta: Boolean) : Op() {
            override fun toString() = "Escrever($uuid)"
        }
        class Ler(val uuid: UUID) : Op() { override fun toString() = "Ler($uuid)" }
        class Avisar(val uuid: UUID) : Op() { override fun toString() = "Avisar($uuid)" }
        class Mtu(val mtu: Int) : Op() { override fun toString() = "Mtu($mtu)" }
    }

    private var gatt: BluetoothGatt? = null
    private val fila = ArrayDeque<Op>()
    private var emCurso: Op? = null
    private val caracteristicas = HashMap<UUID, BluetoothGattCharacteristic>()
    var pronto = false
        private set

    private val timeoutOp = Runnable {
        Log.w(TAG, "operação sem resposta: $emCurso")
        emCurso = null
        proxima()
    }

    fun ligar() {
        // autoConnect=false: ligação direta e rápida, com descoberta de serviços completa.
        // Com true havia reconexões que limpavam as características a meio de uma operação.
        gatt = dispositivo.connectGatt(contexto, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun fechar() {
        pronto = false
        fila.clear()
        emCurso = null
        handler.removeCallbacks(timeoutOp)
        gatt?.disconnect()
        gatt?.close()
        gatt = null
    }

    fun tem(uuid: UUID) = caracteristicas.containsKey(uuid)

    /** Escreve [valor] em [uuid]; com [semResposta], sem confirmação do aparelho (o Withings, como no Gadgetbridge). */
    fun escrever(uuid: UUID, valor: ByteArray, semResposta: Boolean = false) =
        juntar(Op.Escrever(uuid, valor, semResposta))
    fun ler(uuid: UUID) = juntar(Op.Ler(uuid))
    fun avisar(uuid: UUID) = juntar(Op.Avisar(uuid))
    fun pedirMtu(mtu: Int) = juntar(Op.Mtu(mtu))

    private fun juntar(op: Op) {
        fila.addLast(op)
        if (emCurso == null) proxima()
    }

    private fun proxima() {
        handler.removeCallbacks(timeoutOp)
        val g = gatt ?: return
        while (true) {
            val op = fila.removeFirstOrNull() ?: run { emCurso = null; return }
            emCurso = op
            // Com o Bluetooth a desligar, o serviço morre e as chamadas lançam (DeadObjectException): conta como não arrancou.
            val iniciou = try { when (op) {
                is Op.Escrever -> caracteristicas[op.uuid]?.let {
                    val tipo = if (op.semResposta) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else it.writeType
                    g.writeCharacteristic(it, op.valor, tipo) == BluetoothGatt.GATT_SUCCESS
                } ?: false
                is Op.Ler -> caracteristicas[op.uuid]?.let { g.readCharacteristic(it) } ?: false
                is Op.Avisar -> caracteristicas[op.uuid]?.let { c ->
                    g.setCharacteristicNotification(c, true)
                    val d = c.getDescriptor(CCCD)
                    val indicavel = c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                    val valor = if (indicavel) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                                else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    d != null && g.writeDescriptor(d, valor) == BluetoothGatt.GATT_SUCCESS
                } ?: false
                is Op.Mtu -> g.requestMtu(op.mtu)
            } } catch (e: RuntimeException) {
                Log.w(TAG, "operação rebentou: $op", e)
                false
            }
            if (iniciou) {
                handler.postDelayed(timeoutOp, 10_000)
                return
            }
            Log.w(TAG, "operação não arrancou: $op (mapa=${caracteristicas.size})")
            if (op is Op.Escrever) ouvinte.escritaFalhou(op.uuid)
        }
    }

    private fun concluida() {
        emCurso = null
        proxima()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, novo: Int) {
            handler.post {
                Log.i(TAG, "ligação: status=$status novo=$novo")
                if (novo == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices()
                } else {
                    Log.i(TAG, "a limpar mapa por desligar (novo=$novo)")
                    pronto = false
                    fila.clear()
                    emCurso = null
                    caracteristicas.clear()
                    ouvinte.desligado()
                    // Se ninguém fechou a ligação no desligado(), volta a ligar quando o relógio reaparecer
                    // (o connect() de um BluetoothGatt existente espera pelo aparelho, como o autoConnect).
                    if (gatt === g) g.connect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                val novas = HashMap<UUID, BluetoothGattCharacteristic>()
                for (s in g.services) for (c in s.characteristics) novas[c.uuid] = c
                // Não apagar um mapa bom por causa de uma redescoberta vazia transitória.
                Log.i(TAG, "serviços: status=$status chars=${novas.size} tem0005=${novas.containsKey(java.util.UUID.fromString("3dda0005-957f-7d4a-34a6-74696673696d"))} servs=${g.services.map { it.uuid.toString().take(8) }}")
                if (novas.isEmpty() && caracteristicas.isNotEmpty()) return@post
                caracteristicas.clear()
                caracteristicas.putAll(novas)
                pronto = true
                ouvinte.ligado()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) ouvinte.escritaFalhou(c.uuid)
                concluida()
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, valor: ByteArray, status: Int) {
            handler.post {
                if (status == BluetoothGatt.GATT_SUCCESS) ouvinte.lido(c.uuid, valor)
                concluida()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            handler.post { concluida() }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                // O Android ou o aparelho também negoceiam o MTU sozinhos ao ligar, antes da descoberta dos serviços:
                // só conta a resposta ao nosso pedido (a 14/12/2026, o Withings mandava o primeiro pedido sem
                // características e ficava em ciclo).
                if (emCurso !is Op.Mtu) return@post
                ouvinte.mtu(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
                concluida()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, valor: ByteArray) {
            handler.post { ouvinte.mudou(c.uuid, valor) }
        }
    }

    companion object {
        private const val TAG = "Swatchy.Gatt"
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
