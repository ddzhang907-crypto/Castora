"""Render the approved original artwork for Android. Run from any directory with the review tools installed."""

import base64
from io import BytesIO
from pathlib import Path
import tempfile
import xml.etree.ElementTree as ET
from PIL import Image
from render import Browser, ROOT

RES = ROOT.parents[2] / "app/src/main/res"


def android_paths(svg):
    paths = []
    for node in ET.fromstring(svg):
        a = node.attrib
        if node.tag == "path":
            d = a["d"]
        elif node.tag in ("circle", "ellipse"):
            x, y = float(a["cx"]), float(a["cy"])
            rx, ry = float(a.get("r", a.get("rx"))), float(a.get("r", a.get("ry")))
            d = f"M{x - rx},{y}a{rx},{ry} 0 1,0 {2 * rx},0a{rx},{ry} 0 1,0 {-2 * rx},0z"
        elif node.tag == "rect":
            x, y, w, h = (float(a[k]) for k in ("x", "y", "width", "height"))
            r = float(a.get("rx", 0))
            d = f"M{x + r},{y}h{w - 2 * r}q{r},0 {r},{r}v{h - 2 * r}q0,{r} {-r},{r}h{2 * r - w}q{-r},0 {-r},{-r}v{2 * r - h}q0,{-r} {r},{-r}z"
        else:
            raise ValueError(node.tag)
        fill = "#283F70" if a.get("fill") == "currentColor" else "#00000000"
        stroke = "#00000000" if a.get("stroke") == "none" else "#283F70"
        paths.append(
            f'    <path android:fillColor="{fill}" android:strokeColor="{stroke}" android:strokeWidth="{a.get("stroke-width", "1.65")}" android:strokeLineCap="round" android:strokeLineJoin="round" android:pathData="{d}" />'
        )
    return "\n".join(paths)


def vector(path, w, h, vpw, vph, content):
    path.write_text(
        f'<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="{w}dp" android:height="{h}dp" android:viewportWidth="{vpw}" android:viewportHeight="{vph}">\n{content}\n</vector>\n',
        encoding="utf-8",
    )


def render(b, css, body, w, h, scale=1):
    b.show((ROOT / "app.html").as_uri() + "?frame=1", w, h, scale)
    b.call(
        "Emulation.setDefaultBackgroundColorOverride", color=dict(r=0, g=0, b=0, a=0)
    )
    b.js(
        """document.documentElement.style.background='transparent';
      document.body.style.background='transparent';
      const s=document.createElement('style');document.head.append(s);s.textContent=%s;
      document.body.innerHTML=%s;
      new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))"""
        % (repr(css), body)
    )
    raw = b.call("Page.captureScreenshot", format="png", fromSurface=True)["data"]
    return Image.open(BytesIO(base64.b64decode(raw))).convert("RGBA")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        b = Browser(Path(tmp))
        try:
            art = render(
                b,
                "body{display:grid;place-items:center}.devices{width:480px;margin:0}",
                "homeDevices()",
                480,
                339,
                3,
            )
            out = RES / "drawable-nodpi"
            for key in "arrow left right down open check wifi ethernet hotspot offline settings tv phone laptop cast play pause end music link help".split():
                vector(
                    RES / f"drawable/cast_{key}.xml",
                    24,
                    24,
                    24,
                    24,
                    android_paths(b.js("icon(" + repr(key) + ")")),
                )
            mark = android_paths(b.js("brand().match(/<svg.*?<\\/svg>/)[0]"))
            vector(RES / "drawable/cast_mark.xml", 40, 32, 40, 32, mark)
            inset = (
                '<group android:translateX="26" android:translateY="31" android:scaleX="1.4" android:scaleY="1.4">\n'
                + mark
                + "\n    </group>"
            )
            vector(RES / "drawable/ic_screen.xml", 108, 108, 108, 108, inset)
            tile = '<path android:fillColor="#E2E9F5" android:pathData="M24 2h60q22 0 22 22v60q0 22-22 22H24Q2 106 2 84V24Q2 2 24 2Z"/>'
            vector(
                RES / "mipmap-anydpi/ic_launcher.xml",
                48,
                48,
                108,
                108,
                tile + "\n" + inset,
            )
            for name, size in [("compact", (640, 452)), ("wide", (1152, 813))]:
                art.resize(size, Image.Resampling.LANCZOS).save(
                    out / f"passage_{name}.webp", quality=87, method=6
                )
            film = Image.open(ROOT / "assets/film.webp")
            film.thumbnail((480, 270), Image.Resampling.LANCZOS)
            film.save(out / "guide_film.webp", quality=84, method=6)
            for locale in ["", "-zh-rCN"]:
                label_css = "" if locale else ".brand span{display:none}"
                banner = render(
                    b,
                    label_css
                    + "body{background:#f5f6f8!important;display:grid;place-items:center}.brand{transform:scale(1.55)}",
                    "brand()",
                    320,
                    180,
                    3,
                )
                for dpi, width in [
                    ("mdpi", 160),
                    ("hdpi", 240),
                    ("xhdpi", 320),
                    ("xxhdpi", 480),
                    ("xxxhdpi", 640),
                ]:
                    banner.resize(
                        (width, width * 9 // 16), Image.Resampling.LANCZOS
                    ).convert("RGB").save(
                        RES / f"drawable{locale}-{dpi}/tv_banner.png", optimize=True
                    )
        finally:
            b.close()
