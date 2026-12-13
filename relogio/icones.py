# Ícones das apps do relógio: um desenho vetorial da Swatchy (relativo a app/src/main/res) passa a SVG e o rsvg-convert
# desenha-o; só conta a transparência, desenhada a branco, em RLE (rle.py). O desenho "-" dá um ícone vazio, para um
# lugar da disposição que às vezes não mostra nada.
# Uso: icones.py <pasta> <desenho> <nome>:<lado> [<nome>:<lado> ...]
import io, subprocess, sys, pathlib
import xml.etree.ElementTree as ET
from PIL import Image
from rle import rle

RES = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/res"
A = "{http://schemas.android.com/apk/res/android}"


def desenhar(desenho, lado):
    if desenho == "-":
        return Image.new("LA", (lado, lado), (255, 0))
    v = ET.parse(RES / desenho).getroot()
    caminhos = "".join(
        f'<path d="{p.get(A + "pathData")}" fill="white" fill-rule="{"evenodd" if p.get(A + "fillType") == "evenOdd" else "nonzero"}"/>'
        for p in v.iter("path"))
    svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {v.get(A + "viewportWidth")} {v.get(A + "viewportHeight")}">'
           f'{caminhos}</svg>')
    png = subprocess.run(["rsvg-convert", "-w", str(lado * 4), "-h", str(lado * 4)], input=svg.encode(),
                         capture_output=True, check=True).stdout
    im = Image.open(io.BytesIO(png)).convert("RGBA")
    alfa = im.getchannel("A").resize((lado, lado), Image.LANCZOS)
    return Image.merge("LA", (Image.new("L", (lado, lado), 255), alfa))


pasta, desenho = pathlib.Path(sys.argv[1]), sys.argv[2]
for arg in sys.argv[3:]:
    nome, lado = arg.rsplit(":", 1)
    (pasta / nome).write_bytes(rle(desenhar(desenho, int(lado))))
