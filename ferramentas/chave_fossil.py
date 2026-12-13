#!/usr/bin/env python3
"""Tira dos servidores da Fossil a chave secreta de cada relógio da conta.

Duas formas de entrar:
  chave_fossil.py           email e senha da conta Fossil
  chave_fossil.py --google  token de acesso OAuth do Google (contas criadas com "Entrar com Google")

O que se escreve não aparece no terminal. As chaves ficam em ~/.config/swatchy/chaves.json,
só legível pelo dono, e não são impressas.

Procedimento de https://gadgetbridge.org/basics/pairing/fossil-server, com o servidor
api.fossil.linkplatforms.com: o c.fossil.com que lá vem está atrás de um desafio da Cloudflare
que recusa scripts (verificado a 1/12/2026). O login Google é o /rpc/auth/login-with da app.
"""
import base64
import getpass
import json
import os
import pathlib
import sys
import urllib.error
import urllib.request

URL = "https://api.fossil.linkplatforms.com/v2.1/"
DESTINO = pathlib.Path.home() / ".config" / "swatchy" / "chaves.json"


def pedido(caminho, corpo=None, token=None):
    cabecalhos = {"User-Agent": "okhttp/4.9.3", "Content-Type": "application/json", "locale": "pt_PT"}
    if token:
        cabecalhos["Authorization"] = "Bearer " + token
    dados = json.dumps(corpo).encode() if corpo is not None else None
    req = urllib.request.Request(URL + caminho, data=dados, headers=cabecalhos)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        sys.exit(f"{caminho}: HTTP {e.code} {e.read()[:300].decode(errors='replace')}")


if "--google" in sys.argv:
    google = getpass.getpass("Token de acesso do Google: ").strip()
    sessao = pedido("rpc/auth/login-with", {"service": "google", "token": google})
else:
    email = input("Email da conta Fossil: ").strip()
    senha = getpass.getpass("Senha da conta Fossil: ")
    sessao = pedido("rpc/auth/login", {"email": email, "password": senha})

token = sessao.get("accessToken")
if not token:
    sys.exit(f"A Fossil não devolveu sessão; campos recebidos: {sorted(sessao)}")
itens = pedido("users/me/device-secret-keys", token=token)["_items"]

chaves = {}
for x in itens:
    segredo = x.get("secretKey")
    chaves[x["id"]] = base64.b64decode(segredo).hex()[:32] if segredo else None

os.umask(0o077)
DESTINO.parent.mkdir(parents=True, exist_ok=True)
DESTINO.write_text(json.dumps(chaves, indent=1) + "\n")
DESTINO.chmod(0o600)

for ident, chave in chaves.items():
    print(f"{ident}: {'chave guardada' if chave else 'SEM chave'}")
print(f"Gravado em {DESTINO}")
