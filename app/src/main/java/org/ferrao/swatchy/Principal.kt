package org.ferrao.swatchy

import android.Manifest
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.unit.IntOffset
import java.io.IOException
import java.util.Calendar
import java.util.regex.Pattern
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.companion.BluetoothLeDeviceFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@SuppressLint("MissingPermission")
@OptIn(ExperimentalMaterial3Api::class)
class Principal : ComponentActivity() {
    private lateinit var defs: Definicoes

    /** Sobe sempre que o serviço avisa de uma mudança (ou ao voltar à app): o ecrã volta a ler os dados. */
    private var versao by mutableIntStateOf(0)
    private val atualizar: () -> Unit = { versao++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        defs = Definicoes(this)
        setContent {
            Tema {
                // o ecrã principal guarda o seu estado (onde estava o deslize) enquanto se vê o registo
                val estados = rememberSaveableStateHolder()
                var verRegisto by rememberSaveable { mutableStateOf<Registo?>(null) }
                val aVer = verRegisto
                if (aVer != null) EcraRegisto(aVer) { verRegisto = null }
                else estados.SaveableStateProvider("principal") { Ecra { verRegisto = it } }
            }
        }
        val faltam = PERMISSOES.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (faltam.isNotEmpty()) pedirPermissoes.launch(faltam.toTypedArray())
        else if (Nucleo.relogio == null && Nucleo.withings == null) arrancar()
    }

    private val pedirPermissoes =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { arrancar() }

    private val registar = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { versao++ }

    /**
     * Associa a Swatchy ao relógio pelo sistema, como app de relógio companheira (o Android pede confirmação uma vez):
     * só assim o menu do relógio pode trocar o "não incomodar" do telemóvel ([Menu]).
     */
    private fun registarRelogio() {
        val endereco = defs.endereco ?: return
        val pedido = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(endereco).build())
            .setSingleDevice(true)
            .setDeviceProfile(AssociationRequest.DEVICE_PROFILE_WATCH)
            .build()
        val falhou = { erro: CharSequence? -> Toast.makeText(this, "O registo falhou: $erro", Toast.LENGTH_LONG).show() }
        try {
            getSystemService(CompanionDeviceManager::class.java).associate(pedido, mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) =
                    registar.launch(IntentSenderRequest.Builder(intentSender).build())

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    versao++
                }

                override fun onFailure(error: CharSequence?) = falhou(error)
            })
        } catch (e: RuntimeException) {
            Log.w("Swatchy", "registo do relógio", e)
            falhou(e.message)
        }
    }

    /**
     * Procura um Withings ("ScanWatch…") pelo diálogo do sistema e emparelha-o: o Android pede o PIN que o relógio
     * mostrar; emparelhado, a Swatchy liga-se a ele em paralelo com o Fossil ([Withings]). Depois de dissociado na app
     * da Withings, ele anuncia-se com um endereço novo, sem nome conhecido, e a procura do Android não o mostra (o
     * Gadgetbridge também emparelha ele próprio).
     */
    private fun emparelharWithings() {
        val pedido = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothLeDeviceFilter.Builder().setNamePattern(Pattern.compile("ScanWatch.*")).build())
            .setSingleDevice(false)
            .build()
        val falhou = { erro: CharSequence? -> Toast.makeText(this, "Withings: $erro", Toast.LENGTH_LONG).show() }
        try {
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            cdm.associate(pedido, mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) =
                    registar.launch(IntentSenderRequest.Builder(intentSender).build())

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    val a = associationInfo.associatedDevice
                    val d = a?.bleDevice?.device ?: a?.bluetoothDevice ?: return falhou("o sistema não deu o relógio")
                    emparelhar(d)
                }

                override fun onFailure(error: CharSequence?) = falhou(error)
            })
        } catch (e: RuntimeException) {
            Log.w("Swatchy", "procurar o Withings", e)
            falhou(e.message)
        }
    }

    /**
     * A Swatchy larga o Withings: esquece-o (e a instalação dele), desfaz a associação ao sistema e reinicia o serviço
     * sem ele. O segredo fica: o relógio só o perde num reset, e sem ele não se volta a um que não o fez (a instalação
     * seguinte grava outro). O emparelhamento Bluetooth só se desfaz nas definições do Android (ou no Emparelhar).
     */
    private fun esquecerWithings() {
        val endereco = defs.withings ?: return
        defs.withings = null
        defs.withingsCalibrado = null
        defs.withingsConfigurado = null
        val cdm = getSystemService(CompanionDeviceManager::class.java)
        cdm.myAssociations.filter { it.deviceMacAddress?.toString().equals(endereco, ignoreCase = true) }
            .forEach { runCatching { cdm.disassociate(it.id) } }
        Servico.reiniciar(this)
        versao++
        Toast.makeText(this, "Withings esquecido; esquece-o também nas definições Bluetooth", Toast.LENGTH_LONG).show()
    }

    /**
     * Emparelha [d] (o Android pede o PIN) e, emparelhado, guarda-o como o Withings e reinicia o serviço. Um
     * emparelhamento antigo (de antes do reset do relógio, que as definições Bluetooth não mostram) desfaz-se primeiro.
     */
    private fun emparelhar(d: BluetoothDevice) {
        var aDesfazer = d.bondState == BluetoothDevice.BOND_BONDED
        val recetor = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val outro = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                if (outro?.address != d.address) return
                when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> {
                        unregisterReceiver(this)
                        defs.withings = d.address
                        Servico.reiniciar(c)
                        versao++
                        Toast.makeText(c, "Withings emparelhado", Toast.LENGTH_LONG).show()
                    }
                    BluetoothDevice.BOND_NONE -> if (aDesfazer) {
                        aDesfazer = false
                        if (!d.createBond()) falhou(this, "o Android recusou emparelhar")
                    } else {
                        falhou(this, "o emparelhamento falhou")
                    }
                }
            }
        }
        registerReceiver(recetor, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        when {
            !aDesfazer -> if (!d.createBond()) falhou(recetor, "o Android recusou emparelhar")
            !desfazerEmparelhamento(d) -> falhou(recetor, "o Android não deixou desfazer o emparelhamento antigo")
        }
    }

    private fun falhou(recetor: BroadcastReceiver, porque: String) {
        unregisterReceiver(recetor)
        Toast.makeText(this, "Withings: $porque", Toast.LENGTH_LONG).show()
    }

    /** O removeBond do Android, escondido das apps (o Gadgetbridge usa-o da mesma maneira). */
    private fun desfazerEmparelhamento(d: BluetoothDevice) =
        runCatching { d.javaClass.getMethod("removeBond").invoke(d) as Boolean }.getOrDefault(false)

    private fun arrancar() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        defs.importarChaveExterna()
        defs.importarTokenHaExterno()
        if (defs.endereco == null) {
            getSystemService(BluetoothManager::class.java).adapter.bondedDevices
                .firstOrNull { it.name?.contains("Fossil", ignoreCase = true) == true }
                ?.let { defs.endereco = it.address }
        }
        Servico.reiniciar(this)
        versao++
    }

    override fun onResume() {
        super.onResume()
        Nucleo.observadores += atualizar
        versao++
    }

    override fun onPause() {
        Nucleo.observadores -= atualizar
        super.onPause()
    }

    // ---- ecrã ----

    @Composable
    private fun Ecra(abrirRegisto: (Registo) -> Unit) {
        val r = Nucleo.relogio
        val ligado = r?.pronto == true
        val temChave = remember(versao) { defs.chave() != null }
        val registado = remember(versao) { Menu.registado(this) }
        val apps = remember(versao) { defs.appsRelogio }
        // por botão: o evento, o nome da app e se ela falta no relógio (o botão fica sem app)
        val botoes = remember(versao) { r?.let { relogio ->
            val app = relogio.appsDosBotoes().toMap()
            relogio.eventosBotoes().map { evento ->
                val nome = app[evento]
                Triple(evento, nome?.let { NOMES_APPS[it] ?: it } ?: "Nada",
                    nome != null && nome !in apps && !relogio.foraDaLista(nome))
            }
        }.orEmpty() }
        val fundo = remember(versao) { r?.fundoAVista }
        val nomeRelogio = remember(versao) {
            defs.endereco?.let { e ->
                runCatching { getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(e).name }.getOrNull() ?: e
            }
        }

        var aVibrar by remember { mutableStateOf(false) }
        var calibrar by remember { mutableStateOf(false) }
        var escolherRelogio by remember { mutableStateOf(false) }
        var negociar by remember { mutableStateOf(false) }
        var reiniciar by remember { mutableStateOf(false) }
        var editarConta by remember { mutableStateOf(false) }
        var editarHa by remember { mutableStateOf(false) }
        val enderecoHa = remember(versao) { defs.haEndereco }
        var opcoesWithings by remember { mutableStateOf(false) }
        var calibrarWithings by remember { mutableStateOf(false) }
        val withingsPronto = remember(versao) { Nucleo.withings?.pronto == true }
        val emailFossil = remember(versao) { ContaFossil(this).email }
        val temWithings = remember(versao) { defs.withings != null }
        val nomeWithings = remember(versao) {
            defs.withings?.let { e ->
                val adaptador = getSystemService(BluetoothManager::class.java).adapter
                runCatching { adaptador.getRemoteDevice(e).name }.getOrNull() ?: e
            }
        }
        // o estado e a bateria do Withings, na linha dele (o cabeçalho é do Fossil)
        val estadoWithings = remember(versao) {
            Nucleo.withings?.let { w ->
                w.estado.replaceFirstChar { it.uppercase() } + if (w.bateria >= 0) " · ${w.bateria} %" else ""
            }
        }
        var aoContrario by remember { mutableStateOf(defs.aoContrario) }

        val (estado, cor) = when {
            !temChave -> "Sem chave" to MaterialTheme.colorScheme.error
            defs.endereco == null -> "Nenhum relógio escolhido" to MaterialTheme.colorScheme.error
            ligado -> "Ligado" to Color(0xFF66BB6A)
            else -> Nucleo.estado.replaceFirstChar { it.uppercase() } to Color(0xFFFFB300)
        }

        Scaffold(containerColor = MaterialTheme.colorScheme.background) { margens ->
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(margens)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Cabecalho(nomeRelogio ?: "Swatchy", estado, cor, defs.bateria.takeIf { it >= 0 })

                if (r != null) Previsao(fundo, aoContrario)

                if (ligado) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Acao(Icons.Filled.Refresh, "Sincronizar", Modifier.weight(1f)) { r.sincronizar(); r.refazerFundo() }
                        Acao(Icons.Filled.Search, if (aVibrar) "Parar" else "Encontrar", Modifier.weight(1f)) {
                            aVibrar = !aVibrar
                            r.encontrar(aVibrar)
                        }
                    }
                }

                if (botoes.isNotEmpty()) Cartao("Botões") {
                    for ((evento, app, falta) in botoes) {
                        Opcao(
                            rememberVectorPainter(iconeDoBotao(evento)), NOMES_BOTOES[evento] ?: evento,
                            if (falta) "A app não está no relógio" else null, erro = falta,
                        ) {
                            Text(
                                app, style = MaterialTheme.typography.bodyLarge,
                                color = if (falta) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Cartao("Definições") {
                    Opcao(painterResource(R.drawable.ic_watch), "Relógio", nomeRelogio ?: "Nenhum escolhido",
                        aoTocar = { escolherRelogio = true })
                    Opcao(rememberVectorPainter(Icons.Filled.Home), "Home Assistant",
                        enderecoHa ?: "Por pôr: o endereço e as entidades da caldeira e da voz",
                        aoTocar = { editarHa = true })
                    Opcao(rememberVectorPainter(Icons.Filled.AccountCircle), "Conta Fossil",
                        emailFossil ?: "Para ir buscar sozinha a chave nova do relógio, depois de um reset",
                        aoTocar = { editarConta = true })
                    if (r != null) {
                        Opcao(rememberVectorPainter(Icons.Filled.Settings), "Ligar de novo ao relógio",
                            "Refaz a ligação; se o relógio pedir, confirma lá", aoTocar = { r.ligarDeNovo() })
                    }
                    if (!registado && defs.endereco != null) {
                        Opcao(painterResource(R.drawable.ic_bedtime), "Registar como app do relógio",
                            "Para o menu do relógio trocar o não incomodar", aoTocar = { registarRelogio() })
                    }
                    val alternar: () -> Unit = {
                        aoContrario = !aoContrario
                        defs.aoContrario = aoContrario
                        r?.refazerFundo()
                    }
                    Opcao(painterResource(R.drawable.ic_replay), "Ponteiros ao contrário", aoTocar = alternar) {
                        Switch(aoContrario, onCheckedChange = { alternar() })
                    }
                    if (ligado) {
                        Opcao(rememberVectorPainter(Icons.Filled.Build), "Calibrar ponteiros", aoTocar = {
                            r.controlarPonteiros()
                            calibrar = true
                        })
                        Opcao(painterResource(R.drawable.ic_power), "Reiniciar o relógio",
                            aoTocar = { reiniciar = true })
                    }
                    if ((!temChave || r?.chaveRecusada == true) && defs.endereco != null) {
                        Opcao(rememberVectorPainter(Icons.Filled.Lock), "Negociar chave nova",
                            if (temChave) "O relógio recusou a chave: cria outra com ele"
                            else "Cria uma chave própria com o relógio", aoTocar = { negociar = true })
                    }
                }

                Cartao(null) {
                    Opcao(rememberVectorPainter(Icons.AutoMirrored.Filled.List), "Registo",
                        aoTocar = { abrirRegisto(Registo.FOSSIL) })
                }

                Cartao("Withings") {
                    Opcao(painterResource(R.drawable.ic_watch), nomeWithings ?: "Emparelhar um Withings",
                        estadoWithings ?: if (temWithings) "Emparelhado; a ligação ainda não arrancou"
                        else "Procura um ScanWatch; escreve no telemóvel o PIN que o relógio mostrar",
                        aoTocar = { if (temWithings) opcoesWithings = true else emparelharWithings() })
                    if (withingsPronto) {
                        Opcao(rememberVectorPainter(Icons.Filled.Build), "Calibrar ponteiros", aoTocar = {
                            Nucleo.withings?.calibrarPonteiros()
                            calibrarWithings = true
                        })
                        Opcao(rememberVectorPainter(Icons.Filled.Refresh), "Repetir a instalação",
                            "As mensagens da app da Withings depois da calibração, do SET_TIME ao SETUP_FINISHED",
                            aoTocar = { Nucleo.withings?.repetirInstalacao() })
                        Opcao(rememberVectorPainter(Icons.Filled.Notifications), "Notificação de teste",
                            "O registo diz se o relógio a pediu", aoTocar = { Nucleo.withings?.notificacaoDeTeste() })
                        Opcao(rememberVectorPainter(Icons.Filled.Search), "Encontrar relógio",
                            "Chamada a fingir e vibração durante 30 s; tocar outra vez para parar",
                            aoTocar = { Nucleo.withings?.encontrar() })
                    }
                    if (temWithings) {
                        Opcao(rememberVectorPainter(Icons.AutoMirrored.Filled.List), "Registo",
                            aoTocar = { abrirRegisto(Registo.WITHINGS) })
                        Opcao(rememberVectorPainter(Icons.AutoMirrored.Filled.List), "Mensagens",
                            "Tudo o que a Swatchy e o relógio trocaram", aoTocar = { abrirRegisto(Registo.MENSAGENS) })
                    }
                }
            }
        }

        if (calibrar) {
            DialogoPonteiros(PONTEIROS, 2, { p, g -> r?.moverPonteiro(p, g) }, { r?.guardarPonteiros() }) {
                calibrar = false
            }
        }
        if (calibrarWithings) {
            val w = Nucleo.withings
            DialogoPonteiros(PONTEIROS_WITHINGS, 0, { p, g -> w?.moverPonteiro(p, g) }, { w?.guardarPonteiros() }) {
                calibrarWithings = false
            }
        }
        if (escolherRelogio) DialogoRelogio { escolherRelogio = false }
        if (editarConta) DialogoConta(emailFossil) { editarConta = false; versao++ }
        if (editarHa) DialogoHomeAssistant { editarHa = false; versao++ }
        if (opcoesWithings) AlertDialog(
            onDismissRequest = { opcoesWithings = false },
            title = { Text("Withings") },
            text = {
                Texto2("Esquecer: a Swatchy larga o relógio (para o instalares noutra app ou de novo); esquece-o " +
                    "também nas definições Bluetooth. Emparelhar: procura outra vez um ScanWatch.")
            },
            confirmButton = {
                TextButton(onClick = { opcoesWithings = false; emparelharWithings() }) { Text("Emparelhar") }
            },
            dismissButton = {
                TextButton(onClick = { opcoesWithings = false; esquecerWithings() }) { Text("Esquecer") }
            },
        )
        if (negociar) DialogoNegociar { negociar = false }
        if (reiniciar) AlertDialog(
            onDismissRequest = { reiniciar = false },
            title = { Text("Reiniciar o relógio?") },
            text = { Texto2("O relógio reinicia e a Swatchy volta a ligar-se quando ele arrancar. Não é a reposição de fábrica.") },
            confirmButton = { TextButton(onClick = { r?.reiniciar(); reiniciar = false }) { Text("Reiniciar") } },
            dismissButton = { TextButton(onClick = { reiniciar = false }) { Text("Cancelar") } },
        )
    }

    /** O nome do relógio ([titulo]), o [estado] da ligação com um ponto na [cor] dele e a [bateria] (%), se houver. */
    @Composable
    private fun Cabecalho(titulo: String, estado: String, cor: Color, bateria: Int?) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(titulo, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).background(cor, CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Texto2(estado)
                }
            }
            if (bateria != null) {
                Spacer(Modifier.width(12.dp))
                Bateria(bateria)
                Spacer(Modifier.width(6.dp))
                Text(
                    "$bateria %", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    /** Uma pilha deitada, cheia até ao [nivel] (%); na cor do erro a partir de [BATERIA_FRACA] para baixo. */
    @Composable
    private fun Bateria(nivel: Int) {
        val cor = if (nivel <= BATERIA_FRACA) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant
        Canvas(Modifier.size(width = 22.dp, height = 12.dp)) {
            val traco = 1.5.dp.toPx()
            val corpo = size.width - 2.dp.toPx()   // sem o bico
            drawRoundRect(
                cor, topLeft = Offset(traco / 2, traco / 2), size = Size(corpo - traco, size.height - traco),
                cornerRadius = CornerRadius(2.dp.toPx()), style = Stroke(traco),
            )
            val bico = Size(size.width - corpo, size.height * 0.4f)
            drawRect(cor, topLeft = Offset(corpo, size.height * 0.3f), size = bico)
            val folga = traco + 1.dp.toPx()
            drawRect(
                cor, topLeft = Offset(folga, folga),
                size = Size((corpo - 2 * folga) * nivel.coerceIn(0, 100) / 100f, size.height - 2 * folga),
            )
        }
    }

    /**
     * O relógio com o desenho da app da Fossil (res/drawable-nodpi/relogio.png, com o ecrã recortado): no ecrã, o fundo
     * que a Swatchy lá pôs, nos 4 cinzentos do ecrã, e por cima os ponteiros à hora do telemóvel. Os ponteiros e o eixo
     * foram recortados do mesmo desenho (ponteiro_horas.png, ponteiro_minutos.png, eixo.png, à mesma escala, com a
     * sombra), e rodam à volta do eixo; no modo [aoContrario], no sentido contrário.
     */
    @Composable
    private fun Previsao(fundo: Bitmap?, aoContrario: Boolean) {
        var agora by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) { while (true) { delay(10_000); agora = System.currentTimeMillis() } }
        val imagem = remember(fundo) { fundo?.let { Mostrador.noEcra(it).asImageBitmap() } }
        val relogio = ImageVector.vectorResource(R.drawable.relogio)
        val horas = ImageVector.vectorResource(R.drawable.ponteiro_horas)
        val minutos = ImageVector.vectorResource(R.drawable.ponteiro_minutos)
        val eixo = ImageVector.vectorResource(R.drawable.eixo)
        val pintores = listOf(relogio, horas, minutos, eixo).map { rememberVectorPainter(it) }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.fillMaxWidth(0.8f).aspectRatio(relogio.viewportWidth / relogio.viewportHeight)) {
                val s = size.width / relogio.viewportWidth
                val c = Offset(DESENHO_CENTRO_X * s, DESENHO_CENTRO_Y * s)
                val e = DESENHO_ECRA * s / (ECRA / 2)
                drawCircle(Color(0xFF1C1C1C), DESENHO_BURACO * s, c)
                clipPath(Path().apply { addOval(Rect(c, ECRA / 2 * e)) }) {
                    if (imagem != null) {
                        drawImage(imagem, dstOffset = IntOffset((c.x - ECRA / 2 * e).toInt(), (c.y - ECRA / 2 * e).toInt()),
                            dstSize = IntSize((ECRA * e).toInt(), (ECRA * e).toInt()), filterQuality = FilterQuality.None)
                    } else {
                        drawCircle(Color(0xFF262626), ECRA / 2 * e, c)   // o preto do ecrã ([Mostrador.NO_ECRA])
                    }
                }
                with(pintores[0]) { draw(size) }
                val hora = Calendar.getInstance().apply { timeInMillis = agora }
                val m = hora.get(Calendar.MINUTE) + hora.get(Calendar.SECOND) / 60f
                val sentido = if (aoContrario) -1 else 1
                val grausHoras = sentido * 30 * (hora.get(Calendar.HOUR) + m / 60)
                peca(pintores[1], horas, c, grausHoras, s, horas.viewportWidth / 2, horas.viewportHeight)
                peca(pintores[2], minutos, c, sentido * 6 * m, s, minutos.viewportWidth / 2, minutos.viewportHeight)
                peca(pintores[3], eixo, c, 0f, s, eixo.viewportWidth / 2, eixo.viewportHeight / 2)
            }
            if (fundo == null) Texto2("Fundo ainda por pôr no relógio nesta ligação")
        }
    }

    /**
     * Desenha o vetor [v] com o seu pintor [p], à escala [s], com o ponto ([pivoX], [pivoY]) do desenho em [c] e rodado
     * [graus] à volta dele (um ponteiro desenhado para as 12 horas, com o eixo no fundo, ou o eixo, com ele ao centro).
     * Desenha-se já no tamanho final, para o vetor sair nítido, e só depois se roda.
     */
    private fun DrawScope.peca(
        p: VectorPainter, v: ImageVector, c: Offset, graus: Float, s: Float, pivoX: Float, pivoY: Float,
    ) = withTransform({ translate(c.x - pivoX * s, c.y - pivoY * s); rotate(graus, Offset(pivoX * s, pivoY * s)) }) {
        with(p) { draw(Size(v.viewportWidth * s, v.viewportHeight * s)) }
    }

    /** Um cartão com linhas ([Opcao]) e, se houver, o [titulo] por cima delas. */
    @Composable
    private fun Cartao(titulo: String?, conteudo: @Composable ColumnScope.() -> Unit) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(vertical = 6.dp)) {
                if (titulo != null) Text(
                    titulo, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 2.dp),
                )
                conteudo()
            }
        }
    }

    /**
     * Uma linha de um [Cartao]: o [icone], o [titulo] e, por baixo, o [detalhe] (na cor do erro com [erro]); no fim,
     * [fim], que por omissão é uma seta quando a linha se toca ([aoTocar]).
     */
    @Composable
    private fun Opcao(
        icone: Painter, titulo: String, detalhe: String? = null, erro: Boolean = false, aoTocar: (() -> Unit)? = null,
        fim: @Composable () -> Unit = {
            if (aoTocar != null) Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (aoTocar != null) Modifier.clickable(onClick = aoTocar) else Modifier)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icone, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(titulo, style = MaterialTheme.typography.bodyLarge)
                if (detalhe != null) Text(
                    detalhe, style = MaterialTheme.typography.bodyMedium,
                    color = if (erro) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            fim()
        }
    }

    /** Os registos que o [EcraRegisto] mostra: o do Fossil (e das notificações), o do Withings e as mensagens dele. */
    private enum class Registo { FOSSIL, WITHINGS, MENSAGENS }

    /**
     * Um registo ([qual]), as últimas [LINHAS_REGISTO] linhas, das recentes para as antigas; o do Fossil com o
     * "Publicar no Home Assistant" por cima. Volta-se ao ecrã principal com [voltar] ou com o gesto de voltar.
     */
    @Composable
    private fun EcraRegisto(qual: Registo, voltar: () -> Unit) {
        BackHandler(onBack = voltar)
        val (titulo, ficheiro) = when (qual) {
            Registo.FOSSIL -> "Registo" to defs.registoApps
            Registo.WITHINGS -> "Registo do Withings" to defs.registoWithings
            Registo.MENSAGENS -> "Mensagens do Withings" to defs.mensagensWithings
        }
        val linhas = remember(versao, qual) {
            runCatching { ficheiro?.takeIf { it.exists() }?.readLines()?.takeLast(LINHAS_REGISTO)?.reversed() }
                .getOrNull().orEmpty()
        }
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { margens ->
            Column(Modifier.fillMaxSize().padding(margens)) {
                Row(
                    Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = voltar) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") }
                    Text(titulo, style = MaterialTheme.typography.titleLarge)
                }
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (qual == Registo.FOSSIL) Cartao(null) {
                        Opcao(
                            rememberVectorPainter(Icons.AutoMirrored.Filled.Send), "Publicar no Home Assistant",
                            "As últimas linhas e o fundo à vista no relógio", aoTocar = { publicarRegisto() },
                        )
                    }
                    if (linhas.isEmpty()) Texto2("Ainda sem registo")
                    else Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (l in linhas) Text(
                            l, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun Acao(icone: ImageVector, rotulo: String, modifier: Modifier, aoTocar: () -> Unit) {
        Surface(
            onClick = aoTocar,
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = modifier,
        ) {
            Column(Modifier.padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(icone, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                Text(rotulo, style = MaterialTheme.typography.labelLarge)
            }
        }
    }

    /** "Publicar no Home Assistant", no registo ([PublicarRegisto]): fora da linha do ecrã, e diz como correu. */
    private fun publicarRegisto() = thread {
        val texto = try {
            "Publicadas ${PublicarRegisto.publicar(defs, Nucleo.relogio?.fundoAVista)} linhas do registo e o fundo"
        } catch (e: IOException) {
            "A publicação falhou: ${e.message}"
        }
        runOnUiThread { Toast.makeText(this, texto, Toast.LENGTH_LONG).show() }
    }

    @Composable
    private fun Linha(titulo: String, detalhe: String?, aoTocar: () -> Unit) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = aoTocar)
                .padding(horizontal = 4.dp, vertical = 10.dp),
        ) {
            Text(titulo, style = MaterialTheme.typography.bodyLarge)
            if (detalhe != null) Texto2(detalhe)
        }
    }

    @Composable
    private fun Texto2(t: String, modifier: Modifier = Modifier) =
        Text(t, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

    // ---- diálogos ----

    /**
     * A calibração dos ponteiros de um relógio: os [ponteiros] (nome e número), o escolhido de início ([inicial]), e
     * como os [mover] (ponteiro, quanto) e [guardar]; no Fossil em graus, no Withings em passos do motor.
     */
    @Composable
    private fun DialogoPonteiros(
        ponteiros: List<Pair<String, Int>>, inicial: Int, mover: (Int, Int) -> Unit, guardar: () -> Unit,
        fechar: () -> Unit,
    ) {
        var ponteiro by remember { mutableIntStateOf(inicial) }
        val desvios = remember { HashMap<Int, Int>() }  // quanto se moveu cada ponteiro
        // Cancelar desfaz os movimentos e depois guarda e larga como o Guardar: sem desvios, a calibração fica igual
        // e o relógio volta a pôr os ponteiros na hora (só largar deixava-os parados nas 12:00).
        val cancelar = {
            for ((p, d) in desvios) if (d != 0) mover(p, -d)
            guardar()
            fechar()
        }
        AlertDialog(
            onDismissRequest = cancelar,
            title = { Text("Calibrar ponteiros") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Texto2("Os ponteiros vão para as 12:00. Acerta cada um até apontar para cima.")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        ponteiros.forEachIndexed { i, (nome, id) ->
                            SegmentedButton(
                                selected = ponteiro == id,
                                onClick = { ponteiro = id },
                                shape = SegmentedButtonDefaults.itemShape(i, ponteiros.size),
                                label = { Text(nome) },
                            )
                        }
                    }
                    for (linha in listOf(listOf(-100, -10, -1), listOf(1, 10, 100))) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (g in linha) OutlinedButton(
                                onClick = { mover(ponteiro, g); desvios[ponteiro] = (desvios[ponteiro] ?: 0) + g },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text(if (g > 0) "+$g" else "$g") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { guardar(); fechar() }) { Text("Guardar") } },
            dismissButton = { TextButton(onClick = cancelar) { Text("Cancelar") } },
        )
    }

    /**
     * O email e a senha da conta Fossil ([ContaFossil]); a senha não se mostra nem se volta a ler: escreve-se de novo
     * para a trocar.
     */
    @Composable
    private fun DialogoConta(email: String?, fechar: () -> Unit) {
        var novoEmail by remember { mutableStateOf(email.orEmpty()) }
        var senha by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = fechar,
            title = { Text("Conta Fossil") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Texto2("Quando o relógio recusar a chave (depois de um reset), a Swatchy vai buscar a nova ao " +
                        "servidor da Fossil com esta conta. A senha fica cifrada no telemóvel.")
                    OutlinedTextField(
                        novoEmail, { novoEmail = it }, label = { Text("Email") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    )
                    OutlinedTextField(
                        senha, { senha = it }, label = { Text("Senha") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { ContaFossil(this@Principal).guardar(novoEmail, senha); fechar() },
                    enabled = novoEmail.isNotBlank() && senha.isNotEmpty(),
                ) { Text("Guardar") }
            },
            dismissButton = {
                Row {
                    if (email != null) TextButton(onClick = { ContaFossil(this@Principal).esquecer(); fechar() }) {
                        Text("Esquecer")
                    }
                    TextButton(onClick = fechar) { Text("Cancelar") }
                }
            },
        )
    }

    /**
     * O Home Assistant da Swatchy ([Definicoes]): o endereço (o token vem por adb, como sempre) e as entidades que ela
     * usa: as da caldeira, para o menu do relógio, o interruptor de ensaio da voz e a pessoa, para o ecrã da caldeira
     * do Withings só em casa.
     */
    @Composable
    private fun DialogoHomeAssistant(fechar: () -> Unit) {
        val campos = remember {
            mutableStateListOf(
                defs.haEndereco.orEmpty(), defs.caldeiraSonda.orEmpty(), defs.caldeiraBanhos.orEmpty(),
                defs.caldeiraAquecer.orEmpty(), defs.caldeiraAlvo.orEmpty(), defs.vozEnsaio.orEmpty(),
                defs.pessoaHa.orEmpty(),
            )
        }
        val rotulos = listOf(
            "Endereço (https://…)", "Temperatura da caldeira (sensor.…)", "Banhos em falta (counter.…)",
            "Aquecer agora (input_boolean.…)", "Temperatura alvo (input_number.…)", "Ensaio da voz (input_boolean.…)",
            "Pessoa, para saber se estás em casa (person.…)",
        )
        AlertDialog(
            onDismissRequest = fechar,
            title = { Text("Home Assistant") },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rotulos.forEachIndexed { i, r ->
                        OutlinedTextField(
                            campos[i], { campos[i] = it }, label = { Text(r) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = if (i == 0) KeyboardType.Uri
                                else KeyboardType.Ascii),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    defs.haEndereco = campos[0]
                    defs.caldeiraSonda = campos[1]
                    defs.caldeiraBanhos = campos[2]
                    defs.caldeiraAquecer = campos[3]
                    defs.caldeiraAlvo = campos[4]
                    defs.vozEnsaio = campos[5]
                    defs.pessoaHa = campos[6]
                    fechar()
                }) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = fechar) { Text("Cancelar") } },
        )
    }

    @Composable
    private fun DialogoRelogio(fechar: () -> Unit) {
        val lista = remember { getSystemService(BluetoothManager::class.java).adapter.bondedDevices.toList() }
        AlertDialog(
            onDismissRequest = fechar,
            title = { Text("Relógio emparelhado") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    lista.forEach { d ->
                        Linha(d.name ?: d.address, if (d.address == defs.endereco) "Atual" else null) {
                            defs.endereco = d.address
                            Servico.reiniciar(this@Principal)
                            versao++
                            fechar()
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = fechar) { Text("Fechar") } },
        )
    }

    @Composable
    private fun DialogoNegociar(fechar: () -> Unit) {
        var progresso by remember { mutableStateOf<String?>(null) }
        var resultado by remember { mutableStateOf<Boolean?>(null) }
        when {
            resultado != null -> AlertDialog(
                onDismissRequest = {},
                title = { Text(if (resultado == true) "Chave negociada" else "Não deu") },
                text = {
                    Texto2(
                        if (resultado == true) "A Swatchy já tem chave própria e vai ligar-se ao relógio."
                        else "Parou aqui: ${progresso.orEmpty()}"
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (resultado == true) Servico.reiniciar(this) else Servico.arrancar(this)
                        versao++
                        fechar()
                    }) { Text("OK") }
                },
            )
            progresso != null -> AlertDialog(
                onDismissRequest = {},
                title = { Text("A negociar") },
                text = { Texto2(progresso!!) },
                confirmButton = {},
            )
            else -> AlertDialog(
                onDismissRequest = fechar,
                title = { Text("Negociar chave nova") },
                text = {
                    Texto2(
                        "Troca uma chave nova com o relógio, como a app da Fossil: com a conta Fossil, o servidor " +
                            "dela responde ao desafio da chave de fábrica. A chave nova substitui a anterior."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val endereco = defs.endereco ?: return@TextButton
                        progresso = "A começar"
                        stopService(Intent(this, Servico::class.java))
                        val dispositivo = getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(endereco)
                        Negociacao(
                            applicationContext, dispositivo,
                            ContaFossil(applicationContext).takeIf { it.email != null },
                            aoProgredir = { t -> runOnUiThread { progresso = t } },
                            aoTerminar = { chave ->
                                runOnUiThread {
                                    if (chave != null) Negociacao.guardar(this, chave)
                                    resultado = chave != null
                                }
                            },
                        ).iniciar()
                    }) { Text("Negociar") }
                },
                dismissButton = { TextButton(onClick = fechar) { Text("Cancelar") } },
            )
        }
    }

    companion object {
        private val PONTEIROS = listOf("Horas" to 1, "Minutos" to 2, "Pequeno" to 3)
        /** Os números do Withings ([Withings.moverPonteiro]). */
        private val PONTEIROS_WITHINGS = listOf("Horas" to 1, "Minutos" to 0, "Passos" to 2)
        private val NOMES_BOTOES = mapOf(
            "middle_short_press_release" to "Meio", "middle_hold" to "Meio (longo)",
            "bottom_short_press_release" to "Baixo",
        )
        private val NOMES_APPS = mapOf(
            "AlexaApp" to "Alexa", "vozSwatchyApp" to "Voz", "workoutApp" to "Treino", "menuSwatchyApp" to "Menu",
            "notificacoesApp" to "Notificações", "telemovelApp" to "Encontrar o telemóvel",
        )
        /** Os botões do relógio estão todos do lado direito: o do meio aponta para lá, os outros para cima e baixo. */
        private fun iconeDoBotao(evento: String) = when {
            evento.startsWith("top") -> Icons.Filled.KeyboardArrowUp
            evento.startsWith("bottom") -> Icons.Filled.KeyboardArrowDown
            else -> Icons.AutoMirrored.Filled.KeyboardArrowRight
        }
        private const val BATERIA_FRACA = 20     // %, a pilha do cabeçalho passa à cor do erro
        private const val LINHAS_REGISTO = 50    // as últimas linhas do registo das apps no ecrã
        private const val ECRA = 240f            // o ecrã do relógio, em píxeis
        // No desenho (relogio.png), em píxeis da imagem: o eixo, o raio do ecrã e o do buraco (ecrã e faixa escura).
        private const val DESENHO_CENTRO_X = 242.1f
        private const val DESENHO_CENTRO_Y = 385.9f
        private const val DESENHO_ECRA = 137.7f
        private const val DESENHO_BURACO = 146.5f
        private val PERMISSOES = listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_CONTACTS,
        )
    }
}

/** Tema escuro com as cores do sistema (Material You) sobre fundo preto. */
@Composable
private fun Tema(conteudo: @Composable () -> Unit) {
    val base = dynamicDarkColorScheme(LocalContext.current)
    MaterialTheme(
        colorScheme = base.copy(
            background = Color.Black,
            surface = Color.Black,
            surfaceContainer = Color(0xFF141414),
            surfaceContainerHigh = Color(0xFF1E1E1E),
        ),
        content = conteudo,
    )
}
