// App de voz do relógio (toque longo do meio no mostrador, ou o meio em "Sem notificações"), no lugar da AlexaApp da
// Fossil. Ao abrir liga o microfone com a função do firmware que a AlexaApp usa, Alexa_stream_action('ON', 1) (1 =
// Opus), e o relógio manda o áudio à Swatchy como mandava o da Alexa. O firmware não deteta o fim da fala: ouve até se
// carregar no botão do meio, que desliga o microfone (Alexa_stream_action('OFF')) e fica "A pensar" à espera do que a
// Swatchy percebeu, com os ponteiros a rodar como na Alexa: a cada [VOLTA_MS], uma volta inteira cada um, o das horas
// para a direita e o dos minutos para a esquerda, de volta às 9 horas. A Swatchy põe-no em config.resposta, já partido
// nas linhas do ecrã (x), e diz se vai em letra grande (g), como o texto das notificações (relogio/notificacoesApp), e
// se está por enviar (e): o comando para o Home Assistant (à vista, o que ele vai fazer: "Vou ligar a luz da sala")
// ou a resposta a uma notificação, que só seguem quando se pedir à Swatchy ("swatchy": "enviar"); o que voltar do
// envio chega da mesma maneira, sem nada por enviar. Se chegar com o microfone ainda ligado (a Swatchy deixa de ouvir
// ao fim de uns segundos), a app desliga-o.
// Cada botão tem um ícone junto dele, só quando faz alguma coisa. O meio faz sempre o mais comum: para de gravar (o
// quadrado), envia o que está por enviar (enviar) ou, com a resposta à vista, grava outro comando (o microfone). O de
// baixo (repetir) grava outra vez, para o que está por enviar ficar de parte. Cima (seta) volta ao mostrador. A meio
// de uma fala, cima desliga o microfone e a Swatchy trata o que já ouviu, mas o que ficar por enviar fica sem efeito:
// ao fechar, a app avisa a Swatchy ("swatchy": "fechar_voz"). Cima longo acende a luz, como em todas as apps da
// Swatchy. Sem toques, volta ao fim de 60 s à espera ou de 30 s com o texto à vista.
// Os ponteiros vão para as 9 horas, como nas notificações (e voltam lá com a resposta); o mostrador repõe-nos na hora
// ao voltar.
return {
    node_name: '',
    manifest: {
        timers: ['sair', 'rodar']
    },
    persist: {},
    config: {},
    aOuvir: false,      // o microfone está ligado
    aPensar: false,     // à espera da resposta, com os ponteiros a rodar
    porEnviar: false,   // à vista, um comando ou um ditado por enviar
    VOLTA_MS: 1800,

    handler: function (event, response) {
        if (event.type === 'system_state_update') {
            event.concerns_this_app = event.de
            event.new_state = event.le
        }
        response.go_home = function (kill_app) {
            response.action = { type: 'go_home', Se: kill_app }
        }
        this.state_machine._(event, response)
    },
    handle_global_event: function (self, state_machine, event, response) {
        if (event.type === 'system_state_update' && event.concerns_this_app === true) {
            state_machine.d(event.new_state === 'visible' ? 'ouvir' : 'background')
        }
        // Cima longo: a luz, como no mostrador (um toque duplo a fingir).
        if (event.type === 'top_hold') response.i = [{ type: 'double_tap', class: 'user' }]
    },
    handle_state_specific_event: function (state, state_phase) {
        // O estado inicial precisa de uma função para os eventos, mesmo vazia (sem ela a app não abre).
        if (state === 'background' && state_phase == 'during') {
            return function (self, state_machine, event, response) {}
        }
        if (state === 'ouvir') {
            if (state_phase == 'entry') {
                return function (self, response) {
                    disable_time_telling()
                    response.move = { h: 270, m: 270, is_relative: false }
                    self.ouvir(response)
                }
            }
            if (state_phase == 'during') {
                return function (self, state_machine, event, response) {
                    var r = self.config.resposta
                    var config = event.type === 'node_config_update' && event.node_name == self.node_name
                    if (config && r) {
                        self.desligar()
                        self.pararDePensar(response)
                        self.porEnviar = r.e
                        self.desenhar(response, r.g, r.x, 30000)
                    } else if (event.type === 'middle_short_press_release' && self.aOuvir) {
                        self.desligar()
                        self.esperar(response, 'A pensar')
                    } else if (event.type === 'middle_short_press_release' && self.porEnviar) {
                        req_data(self.node_name, '"swatchy": "enviar"', 999999, true)
                        self.porEnviar = false
                        self.esperar(response, 'A enviar')
                    } else if (event.type === 'middle_short_press_release' && !self.aOuvir && !self.aPensar) {
                        self.ouvir(response)
                    } else if (event.type === 'bottom_short_press_release' && self.porEnviar) {
                        self.ouvir(response)
                    } else if (event.type === 'timer_expired' && is_this_timer_expired(event, self.node_name, 'rodar')) {
                        if (self.aPensar) self.rodar(response)
                    } else if (event.type === 'top_short_press_release' ||
                        (event.type === 'timer_expired' && is_this_timer_expired(event, self.node_name, 'sair'))) {
                        response.go_home(true)
                    }
                }
            }
            if (state_phase == 'exit') {
                return function (self, response) {
                    stop_timer(self.node_name, 'sair')
                    stop_timer(self.node_name, 'rodar')
                    self.aPensar = false
                    self.desligar()
                    req_data(self.node_name, '"swatchy": "fechar_voz"', 999999, true)
                }
            }
        }
        return
    },
    // Liga o microfone, para um comando novo (ao abrir, ou com o anterior à vista) ou para ditar outra vez.
    ouvir: function (response) {
        this.config.resposta = undefined
        this.porEnviar = false
        Alexa_stream_action('ON', 1)
        this.aOuvir = true
        this.desenhar(response, true, ['A ouvir'], 60000)
    },
    desligar: function () {
        if (!this.aOuvir) return
        Alexa_stream_action('OFF')
        this.aOuvir = false
    },
    // À espera da Swatchy (o que percebeu, ou o que voltou do envio), com o [texto] e os ponteiros a rodar.
    esperar: function (response, texto) {
        this.aPensar = true
        this.rodar(response)
        this.desenhar(response, true, [texto], 60000)
    },
    // Uma volta inteira de cada ponteiro, em sentidos opostos, e a seguinte daqui a [VOLTA_MS].
    rodar: function (response) {
        response.move = { h: 360, m: -360, is_relative: true }
        start_timer(this.node_name, 'rodar', this.VOLTA_MS)
    },
    // Chegou a resposta: os ponteiros param e voltam às 9 horas.
    pararDePensar: function (response) {
        if (!this.aPensar) return
        this.aPensar = false
        stop_timer(this.node_name, 'rodar')
        response.move = { h: 270, m: 270, is_relative: false }
    },
    // Desenha as [linhas], em letra grande (uma por cima dos ponteiros e duas por baixo) ou a 21 px (duas por cima e três
    // por baixo), com os ícones dos botões que fazem alguma coisa, e conta de novo [espera] ms até voltar ao mostrador.
    // As linhas junto aos ícones de cima e de baixo são mais estreitas (Swatchy: EcraNotificacoes.cortarVoz).
    desenhar: function (response, grande, linhas, espera) {
        stop_timer(this.node_name, 'sair')
        start_timer(this.node_name, 'sair', espera)
        var info = { json_file: 'voz_layout', cima: 'icVoltarSwatchy',
            meio: this.aOuvir ? 'icPararSwatchy' : this.aPensar ? 'icVazioSwatchy' :
                this.porEnviar ? 'icEnviarSwatchy' : 'icOuvirSwatchy',
            baixo: this.porEnviar ? 'icRepetirSwatchy' : 'icVazioSwatchy' }
        for (var k = 0; k < 5; k++) info['l' + k] = !grande && linhas[k] ? linhas[k] : ''
        for (var k = 0; k < 3; k++) info['g' + k] = grande && linhas[k] ? linhas[k] : ''
        response.draw = { update_type: 'du4' }
        response.draw[this.node_name] = { layout_function: 'layout_parser_json', layout_info: info }
    },
    init: function () {
        this.state_machine = new state_machine(
            this,
            this.handle_global_event,
            this.handle_state_specific_event,
            undefined,
            'background'
        )
    }
}
