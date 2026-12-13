// App do relógio para ver as notificações pendentes no telemóvel e os eventos do calendário, misturados pela ordem do
// ecrã inicial do Keyarchy, uma entrada de cada vez (toque curto do meio no mostrador).
// Ao abrir pede a lista à Swatchy ("swatchy": "lista"), que a envia para config.lista e a volta a enviar quando muda,
// até receber "fechar". Cada entrada traz um número (n), o título (t) e o texto já partido nas linhas do ecrã (x),
// resumido ou cortado pela Swatchy, se o texto vai em letra grande (g: 25 px, uma linha por cima dos ponteiros e duas
// por baixo, quando é pouco), se tem resposta no telemóvel (r), os botões da notificação (a, só onde o Keyarchy os
// mostra, como o "Fechar" do portão no Home Assistant, cada um com as linhas da ação, l, e se vai a 17 px em vez de 21,
// p) e se se pode dispensar (d). Num evento, o título é a hora ("14:30–15:30", "Dia inteiro" ou "Aniversário"), não há
// resposta nem botões, e pode-se dispensar.
// Como em todas as apps da Swatchy: cima = voltar ao mostrador, cima longo = a luz, meio = escolher, baixo = seguinte
// (às voltas). Aqui o meio faz a ação principal da entrada ([principal]): o primeiro botão dela, senão Responder, senão
// Dispensar; ela está junto ao botão do meio, na faixa à direita do eixo, encostada a um triângulo na beira que aponta
// para o botão (os botões a 21 px, se couberem, Responder e Dispensar a 17); sem ação, a faixa fica em branco e o meio
// não faz nada. O toque longo do meio dispensa, quando se pode e Dispensar não é a principal. Se ao abrir não houver
// nada para ver, abre logo a app de voz ([abrirVoz]): pede-o à Swatchy ("swatchy": "voz") e volta ao mostrador, a quem
// a Swatchy pede que a abra. Se a lista ficar vazia com a app aberta, mostra "Sem notificações", e aí o meio abre a
// voz.
// Um botão ou Dispensar confirmam-se com os ponteiros: abrem-se das 9 horas, o das horas por cima e o dos minutos por
// baixo, e fecham-se nas 3, a apontar para a ação; voltam às 9 quando o ecrã muda (a lista seguinte do telemóvel, a
// entrada seguinte).
// Um botão pede à Swatchy que carregue nele no telemóvel ("swatchy": "botao", com o número e a posição do botão); o que
// ele mudar na notificação chega com a lista seguinte.
// Dispensar pede-o à Swatchy ("swatchy": "dispensar", com o número) e passa à entrada seguinte; a Swatchy envia a lista
// de novo, e a notificação que o telemóvel não deixe dispensar volta a aparecer. Um evento dispensado sai da lista do
// Keyarchy (fica no calendário). Responder avisa a Swatchy ("swatchy": "responder", com o número) e volta ao mostrador,
// a quem a Swatchy pede que abra a app de voz (daqui, o open_app não abria nada): o que se disser lá é a resposta, que
// a Swatchy mostra e só envia com o botão do meio. Sem toques, volta ao mostrador ao fim de 30 s.
// Os ponteiros vão para as 9 horas, para a faixa que a disposição deixa livre à esquerda do eixo, entre as duas linhas
// de cima e as três de baixo; o mostrador repõe-nos na hora ao voltar.
// A estrutura segue o simple-menu e a navigationApp do Gadgetbridge (configuração vinda do telemóvel).
return {
    node_name: '',
    manifest: {
        timers: ['sair']
    },
    persist: {},
    config: {},
    atual: 0,           // índice, na lista, da notificação à vista
    visto: undefined,   // número (n) da notificação à vista, para continuar nela quando chega uma lista nova
    fechados: false,    // os ponteiros estão nas 3 horas, depois de uma ação, até o ecrã mudar
    recebida: false,    // já chegou a primeira lista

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
            state_machine.d(event.new_state === 'visible' ? 'ler' : 'background')
        }
        // Cima longo: a luz, como no mostrador (um toque duplo a fingir).
        if (event.type === 'top_hold') response.i = [{ type: 'double_tap', class: 'user' }]
    },
    handle_state_specific_event: function (state, state_phase) {
        // O estado inicial precisa de uma função para os eventos, mesmo vazia (sem ela a app não abre).
        if (state === 'background' && state_phase == 'during') {
            return function (self, state_machine, event, response) {}
        }
        if (state === 'ler') {
            if (state_phase == 'entry') {
                return function (self, response) {
                    self.config.lista = undefined
                    self.atual = 0
                    self.visto = undefined
                    self.fechados = false
                    self.recebida = false
                    req_data(self.node_name, '"swatchy": "lista"', 999999, true)
                    disable_time_telling()
                    response.move = { h: 270, m: 270, is_relative: false }
                    self.desenhar(response)
                }
            }
            if (state_phase == 'during') {
                return function (self, state_machine, event, response) {
                    var lista = self.config.lista
                    var total = lista ? lista.length : 0
                    if (event.type === 'node_config_update' && event.node_name == self.node_name) {
                        if (!self.recebida && total === 0) {
                            self.abrirVoz(response)
                            return
                        }
                        self.recebida = true
                        self.alinhar()
                        self.ponteirosDeVolta(response)
                        self.desenhar(response)
                    } else if (event.type === 'top_short_press_release') {
                        response.go_home(true)
                    } else if (event.type === 'middle_short_press_release' && total > 0) {
                        var p = lista[self.atual]
                        var acao = self.principal(p)
                        if (!acao) return
                        if (acao.botao) self.carregar(p, response)
                        else if (acao.responder) {
                            req_data(self.node_name, '"swatchy": "responder", "n": ' + p.n, 999999, true)
                            response.go_home(true)
                        } else self.dispensar(p, response)
                    } else if (event.type === 'middle_long_press_release' && total > 0) {
                        var q = lista[self.atual]
                        var principal = self.principal(q)
                        if (q.d && principal && !principal.dispensar) self.dispensar(q, response)
                    } else if (event.type === 'middle_short_press_release' && lista && total === 0) {
                        self.abrirVoz(response)
                    } else if (event.type === 'bottom_short_press_release' && total > 0) {
                        self.atual = (self.atual + 1) % total
                        self.ponteirosDeVolta(response)
                        self.desenhar(response)
                    } else if (event.type === 'timer_expired' && is_this_timer_expired(event, self.node_name, 'sair')) {
                        response.go_home(true)
                    }
                }
            }
            if (state_phase == 'exit') {
                return function (self, response) {
                    stop_timer(self.node_name, 'sair')
                    req_data(self.node_name, '"swatchy": "fechar"', 999999, true)
                }
            }
        }
        return
    },
    // Pede à Swatchy que abra a app de voz e volta ao mostrador, que a abre (daqui, o open_app não abria nada).
    abrirVoz: function (response) {
        req_data(this.node_name, '"swatchy": "voz"', 999999, true)
        response.go_home(true)
    },
    // A ação principal da entrada [p], com as suas linhas (l) e o tamanho (p): o primeiro botão dela, senão Responder,
    // senão Dispensar; undefined se não tiver nenhuma.
    principal: function (p) {
        if (p.a.length > 0) return { l: p.a[0].l, p: p.a[0].p, botao: true }
        if (p.r) return { l: ['Responder'], p: true, responder: true }
        if (p.d) return { l: ['Dispensar'], p: true, dispensar: true }
        return undefined
    },
    // Pede à Swatchy que carregue no primeiro botão de [p] e fica na notificação, com os ponteiros na ação.
    carregar: function (p, response) {
        req_data(this.node_name, '"swatchy": "botao", "n": ' + p.n + ', "i": 0', 999999, true)
        this.ponteirosNaAcao(response)
        this.desenhar(response)
    },
    // Pede à Swatchy que dispense [p], tira-a da lista e passa à seguinte, com os ponteiros na ação.
    dispensar: function (p, response) {
        req_data(this.node_name, '"swatchy": "dispensar", "n": ' + p.n, 999999, true)
        var lista = this.config.lista
        lista.splice(this.atual, 1)
        if (this.atual >= lista.length) this.atual = 0
        this.ponteirosNaAcao(response)
        this.desenhar(response)
    },
    // A confirmação de uma ação: das 9 horas, o ponteiro das horas por cima e o dos minutos por baixo, até às 3; se já
    // lá estavam (outra ação antes de o ecrã mudar), uma volta inteira cada um, de volta às 3.
    ponteirosNaAcao: function (response) {
        var volta = this.fechados ? 360 : 180
        response.move = { h: volta, m: -volta, is_relative: true }
        this.fechados = true
    },
    // Com o ecrã a mudar, os ponteiros voltam às 9 horas, se estavam na ação.
    ponteirosDeVolta: function (response) {
        if (!this.fechados) return
        response.move = { h: 270, m: 270, is_relative: false }
        this.fechados = false
    },
    // Com uma lista nova, continua na notificação que estava à vista, se ainda lá estiver.
    alinhar: function () {
        var lista = this.config.lista
        if (!lista) return
        for (var k = 0; k < lista.length; k++) {
            if (lista[k].n === this.visto) {
                this.atual = k
                return
            }
        }
        if (this.atual >= lista.length) this.atual = 0
    },
    // Desenha a notificação à vista (ou "..." enquanto a lista não chega, ou "Sem notificações" em letra grande, "Sem"
    // por cima dos ponteiros e "notificações" por baixo), com a ação principal junto ao botão do meio, numa linha ao meio
    // da faixa ou em duas, e o triângulo a apontar para o botão (sem ação, o ícone vazio), e conta de novo os 30 s até
    // sair.
    desenhar: function (response) {
        stop_timer(this.node_name, 'sair')
        start_timer(this.node_name, 'sair', 30000)
        var lista = this.config.lista
        var info = { json_file: 'notificacoes_layout', posicao: '', titulo: '...', vazio1: '', vazio2: '', acao: '',
            acao1: '', acao2: '', acaoP: '', acaoP1: '', acaoP2: '', seta: 'icSemSetaSwatchy' }
        for (var k = 0; k < 5; k++) info['l' + k] = ''
        for (var k = 0; k < 3; k++) info['g' + k] = ''
        if (lista && lista.length === 0) {
            info.titulo = ''
            info.vazio1 = 'Sem'
            info.vazio2 = 'notificações'
        }
        if (lista && lista.length > 0) {
            var p = lista[this.atual]
            this.visto = p.n
            info.posicao = (this.atual + 1) + '/' + lista.length
            info.titulo = p.t
            var acao = this.principal(p)
            if (acao) {
                var nome = acao.p ? 'acaoP' : 'acao'
                if (acao.l.length === 1) info[nome] = acao.l[0]
                else {
                    info[nome + '1'] = acao.l[0]
                    info[nome + '2'] = acao.l[1]
                }
                info.seta = 'icSetaSwatchy'
            }
            var linha = p.g ? 'g' : 'l'
            var texto = p.g ? 3 : 5
            for (var k = 0; k < texto; k++) info[linha + k] = p.x[k] || ''
        }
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
