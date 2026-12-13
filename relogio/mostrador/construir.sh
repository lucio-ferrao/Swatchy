#!/bin/sh
# Compila o código do mostrador da Swatchy para os assets, onde o Mostrador.kt o junta ao fundo, às disposições e à
# configuração de cada mostrador, e põe lá também o aviso de "Sem telemóvel": a disposição e o ícone (icones.py,
# com o rsvg-convert). Precisa do jerry-snapshot do JerryScript 2.1.0 (caminho por variável de ambiente).
set -e
cd "$(dirname "$0")"
JERRY_SNAPSHOT=${JERRY_SNAPSHOT:-/home2/src/jerryscript/build/bin/jerry-snapshot}
ASSETS=../../app/src/main/assets/fossil_hr
"$JERRY_SNAPSHOT" generate -f '' open_source_watchface.js -o $ASSETS/openSourceWatchface.bin
cp sem_telemovel_layout.json $ASSETS/sem_telemovel_layout.json
python3 -B ../icones.py $ASSETS drawable/ic_phone_disabled.xml 'icSemTelemovel.rle:24'
