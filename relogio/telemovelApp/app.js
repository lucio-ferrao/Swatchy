// App do relógio para encontrar o telemóvel (no menu do toque curto de baixo, relogio/menuSwatchyApp). Ao abrir pede à
// Swatchy que o ponha a tocar ("swatchy": "tocar"); o botão de cima (voltar, como em todas as apps da Swatchy), ou 60 s
// sem toques, pede-lhe que pare ("parar") e volta ao mostrador. Cima longo acende a luz; o meio e o de baixo não
// fazem nada.
// Os ponteiros vão para as 3 horas, por baixo do ícone e por cima do texto. A estrutura segue a das notificações
// (o simple-menu do Gadgetbridge).
return {
    node_name: '',
    manifest: {
        timers: ['sair']
    },
    persist: {},
    config: {},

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
            state_machine.d(event.new_state === 'visible' ? 'tocar' : 'background')
        }
        // Cima longo: a luz, como no mostrador (um toque duplo a fingir).
        if (event.type === 'top_hold') response.i = [{ type: 'double_tap', class: 'user' }]
    },
    handle_state_specific_event: function (state, state_phase) {
        // O estado inicial precisa de uma função para os eventos, mesmo vazia (sem ela a app não abre).
        if (state === 'background' && state_phase == 'during') {
            return function (self, state_machine, event, response) {}
        }
        if (state === 'tocar') {
            if (state_phase == 'entry') {
                return function (self, response) {
                    req_data(self.node_name, '"swatchy": "tocar"', 999999, true)
                    start_timer(self.node_name, 'sair', 60000)
                    disable_time_telling()
                    response.move = { h: 90, m: 90, is_relative: false }
                    response.draw = { update_type: 'du4' }
                    response.draw[self.node_name] = {
                        layout_function: 'layout_parser_json',
                        layout_info: { json_file: 'telemovel_layout', icone: 'icTelemovel', estado: 'A tocar o telemóvel', ajuda: 'Cima para parar' }
                    }
                }
            }
            if (state_phase == 'during') {
                return function (self, state_machine, event, response) {
                    if (event.type === 'top_short_press_release' ||
                        (event.type === 'timer_expired' && is_this_timer_expired(event, self.node_name, 'sair'))) {
                        req_data(self.node_name, '"swatchy": "parar"', 999999, true)
                        response.go_home(true)
                    }
                }
            }
            if (state_phase == 'exit') {
                return function (self, response) {
                    stop_timer(self.node_name, 'sair')
                    req_data(self.node_name, '"swatchy": "parar"', 999999, true)
                }
            }
        }
        return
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
