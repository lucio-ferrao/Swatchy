#!/bin/sh
# Compila a app do relógio e põe o .wapp nos assets da Swatchy, que a instala sozinha.
# Precisa do jerry-snapshot do JerryScript 2.1.0, do pack.py do Fossil-HR-SDK (caminhos por variável de ambiente) e do
# rsvg-convert. A pasta build/ é gerada por inteiro a partir dos ficheiros daqui.
set -e
cd "$(dirname "$0")"
JERRY_SNAPSHOT=${JERRY_SNAPSHOT:-/home2/src/jerryscript/build/bin/jerry-snapshot}
WATCH_SDK_PATH=${WATCH_SDK_PATH:-/home2/src/Fossil-HR-SDK}
rm -rf build
mkdir -p build/files/code build/files/config build/files/display_name build/files/icons build/files/layout
echo '{"version": "2.2.4.0", "identifier": "notificacoesApp"}' > build/app.json
printf 'Notificacoes' > build/files/display_name/display_name
cp notificacoes_layout.json build/files/layout/notificacoes_layout
python3 -B ../icones.py build/files/icons drawable/ic_fundo_outras.xml '!icon_lg:44' '!icon_sm:44'
python3 -B ../icones.py build/files/icons drawable/ic_seta_botao.xml 'icSetaSwatchy:18'
python3 -B ../icones.py build/files/icons - 'icSemSetaSwatchy:18'
"$JERRY_SNAPSHOT" generate -f '' app.js -o build/files/code/notificacoesApp
python3 "$WATCH_SDK_PATH/tools/pack.py" -i build/ -o ../../app/src/main/assets/fossil_hr/notificacoesApp.wapp
