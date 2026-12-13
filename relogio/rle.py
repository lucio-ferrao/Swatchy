# Imagens das apps do relógio em RLE de 2 bits com transparência, como o Gadgetbridge: cabeçalho (altura, largura),
# pares (contagem até 255, valor) e FF FF; o valor é o cinzento >> 6, com os bits 0b1100 ligados nos píxeis transparentes.


def rle(im):
    dados = im.tobytes()                       # LA: cinzento e transparência, píxel a píxel
    px = [(l >> 6) | (~(a >> 4) & 0b1100) for l, a in zip(dados[0::2], dados[1::2])]
    out = bytearray([im.height, im.width])
    i = 0
    while i < len(px):
        n = 1
        while i + n < len(px) and n < 255 and px[i + n] == px[i]:
            n += 1
        out += bytes([n, px[i]])
        i += n
    return bytes(out + b"\xff\xff")
