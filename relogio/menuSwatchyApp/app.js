// App do relógio com o menu do toque curto de baixo no mostrador: uma opção de cada vez, com o ícone grande, o nome em
// letra grande (em duas linhas, se for comprido) e a posição (1/2), na disposição da app de encontrar o telemóvel, e
// a bateria do relógio no topo ("78 %", do firmware: get_common().battery_soc, redesenhada quando muda). Abre na
// primeira. Como em todas as apps da Swatchy: cima = voltar ao mostrador, cima longo = a luz, meio = escolher
// (abrir), baixo = seguinte (às voltas), cada botão com o seu ícone junto dele (seta para trás, visto e seta para
// baixo, nos lugares dos da app de voz); 15 s sem toques também volta.
// Só o que não tem botão próprio (as notificações e a voz têm): a caldeira, que pede à Swatchy para ligar o "Aquecer
// agora" no Home Assistant ("swatchy": "aquecer"), o "não incomodar", que lhe pede a troca ("swatchy":
// "nao_incomodar"), e encontrar o telemóvel (telemovelApp, que a Swatchy pede ao mostrador que abra, "swatchy":
// "telemovel", porque daqui o open_app não abre nada). As duas primeiras mostram no lugar do nome a resposta que
// a Swatchy põe em config.resposta e voltam ao mostrador 2 s depois. Ao abrir pede à Swatchy ("swatchy": "menu") a
// temperatura da caldeira, os banhos que faltam e se está a aquecer, que ela põe em config.caldeira, para a opção dizer
// "40 °C, 2 banhos" e "A aquecer" ou, junto do botão do meio, "Aquecer", e o estado do "não incomodar", em
// config.nao_incomodar, para a opção dizer "Ligar não incomodar" ou "Desligar não incomodar"; enquanto não chegam,
// dizem só "Caldeira" e "Não incomodar". Os
// ponteiros vão para as 9 horas, como nas outras apps, para a faixa à esquerda do eixo, entre o ícone e o nome; o
// mostrador repõe-nos na hora ao voltar. A estrutura segue a das notificações.
// Os nomes da app, da disposição e dos ícones levam "Swatchy": com os do exemplo (menuApp, menu_layout, icHome) o
// relógio guardava uma cópia nova a cada instalação e o botão não a abria (4/12/2026; suspeita de nomes do sistema).
return {
    node_name: '',
    manifest: {
        timers: ['sair']
    },
    persist: {},
    config: {},
    escolha: 0,             // a opção à vista, em opcoes
    texto: undefined,       // o que aparece em vez do nome (a resposta do "não incomodar")
    // pedido: o que o botão do meio pede à Swatchy; abre: ela pede ao mostrador que abra uma app e o menu volta já ao
    // mostrador; sem ele, o menu mostra a resposta dela.
    opcoes: [
        { nome: 'Caldeira', icone: 'icCaldeiraSwatchy', pedido: 'aquecer' },
        { nome: 'Não incomodar', icone: 'icNaoIncomodarSwatchy', pedido: 'nao_incomodar' },
        { nome: 'Encontrar o telemóvel', icone: 'icTelemovelSwatchy', pedido: 'telemovel', abre: true }
    ],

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
            state_machine.d(event.new_state === 'visible' ? 'menu' : 'background')
        }
        // Cima longo: a luz, como no mostrador (um toque duplo a fingir).
        if (event.type === 'top_hold') response.i = [{ type: 'double_tap', class: 'user' }]
    },
    handle_state_specific_event: function (state, state_phase) {
        // O estado inicial precisa de uma função para os eventos, mesmo vazia (sem ela a app não abre).
        if (state === 'background' && state_phase == 'during') {
            return function (self, state_machine, event, response) {}
        }
        if (state === 'menu') {
            if (state_phase == 'entry') {
                return function (self, response) {
                    self.escolha = 0
                    self.texto = undefined
                    self.config.resposta = undefined
                    self.config.nao_incomodar = undefined
                    self.config.caldeira = undefined
                    req_data(self.node_name, '"swatchy": "menu"', 999999, true)
                    disable_time_telling()
                    response.move = { h: 270, m: 270, is_relative: false }
                    self.desenhar(response, 15000)
                }
            }
            if (state_phase == 'during') {
                return function (self, state_machine, event, response) {
                    var n = self.opcoes.length
                    if (event.type === 'top_short_press_release') {
                        response.go_home(true)
                    } else if (event.type === 'bottom_short_press_release') {
                        self.escolha = (self.escolha + 1) % n
                        self.texto = undefined
                        self.desenhar(response, 15000)
                    } else if (event.type === 'middle_short_press_release') {
                        var o = self.opcoes[self.escolha]
                        req_data(self.node_name, '"swatchy": "' + o.pedido + '"', 999999, true)
                        if (o.abre) {
                            response.go_home(true)
                        } else {
                            self.texto = '...'
                            self.desenhar(response, 5000)
                        }
                    } else if (event.type === 'node_config_update' && event.node_name == self.node_name) {
                        if (self.config.resposta !== undefined) {
                            self.texto = self.config.resposta
                            self.config.resposta = undefined
                            self.desenhar(response, 2000)
                        } else {
                            self.desenhar(response, 15000)
                        }
                    } else if (event.type === 'common_update' && event.battery_soc) {
                        self.pintar(response)
                    } else if (event.type === 'timer_expired' && is_this_timer_expired(event, self.node_name, 'sair')) {
                        response.go_home(true)
                    }
                }
            }
            if (state_phase == 'exit') {
                return function (self, response) {
                    stop_timer(self.node_name, 'sair')
                }
            }
        }
        return
    },
    // Desenha a opção à vista e conta de novo [ms] até voltar ao mostrador.
    desenhar: function (response, ms) {
        stop_timer(this.node_name, 'sair')
        start_timer(this.node_name, 'sair', ms)
        this.pintar(response)
    },
    // Desenha a opção à vista, sem mexer no tempo até voltar ao mostrador.
    pintar: function (response) {
        var o = this.opcoes[this.escolha]
        var bateria = get_common().battery_soc
        var nome = this.partir(this.texto !== undefined ? this.texto : this.nomeDe(o))
        var acao = this.texto !== undefined ? '' : this.acaoDe(o)
        response.draw = { update_type: 'du4' }
        response.draw[this.node_name] = {
            layout_function: 'layout_parser_json',
            layout_info: {
                json_file: 'menu_swatchy_layout',
                cima: 'icMenuVoltarSwatchy',
                meio: acao !== '' ? 'icSetaSwatchy' : 'icMenuEscolherSwatchy',
                baixo: 'icMenuSeguinteSwatchy',
                icone: o.icone,
                nome1: nome[0],
                nome2: nome[1],
                acao: acao,
                bateria: bateria === undefined ? '' : bateria + ' %',
                posicao: (this.escolha + 1) + '/' + this.opcoes.length
            }
        }
    },
    // [s] em uma ou duas linhas, para a letra grande: partida no "\n", se tiver; senão até 14 letras numa linha, ou
    // partida no último espaço que deixa a primeira com 14 letras ou menos (a primeira linha é a mais larga).
    partir: function (s) {
        var n = s.indexOf('\n')
        if (n >= 0) return [s.substring(0, n), s.substring(n + 1)]
        if (s.length <= 14) return [s, '']
        var k = s.lastIndexOf(' ', 14)
        return k > 0 ? [s.substring(0, k), s.substring(k + 1)] : [s, '']
    },
    // O nome da opção [o]; o da caldeira e o do "não incomodar" dizem o estado e o que o toque faz, quando a Swatchy
    // já os disse ("40 °C, 2 banhos" na primeira linha e, a aquecer, "A aquecer" na segunda; desligado, o comando vai
    // para junto do botão, [acaoDe]).
    nomeDe: function (o) {
        if (o.pedido === 'aquecer') {
            var c = this.config.caldeira
            if (c === undefined) return o.nome
            return c.temperatura + ' °C, ' + c.banhos + (c.banhos === 1 ? ' banho' : ' banhos') + '\n'
                + (c.a_aquecer ? 'A aquecer' : '')
        }
        if (o.pedido !== 'nao_incomodar' || this.config.nao_incomodar === undefined) return o.nome
        return this.config.nao_incomodar ? 'Desligar não incomodar' : 'Ligar não incomodar'
    },
    // O comando do botão do meio, escrito junto dele, com a seta no lugar do visto (como a ação na app das
    // notificações): "Aquecer", na caldeira com o "Aquecer agora" desligado; nas outras, nenhum.
    acaoDe: function (o) {
        var c = this.config.caldeira
        return (o.pedido === 'aquecer' && c !== undefined && !c.a_aquecer) ? 'Aquecer' : ''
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
