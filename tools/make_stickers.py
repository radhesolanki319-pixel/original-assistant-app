#!/usr/bin/env python3
"""Jenna meme sticker pack banao: chehra + neeche bada bold text.
WhatsApp niyam: 512x512 WebP, har file 100KB se kam; tray 96x96 PNG.
Chalao: python3 tools/make_stickers.py (repo jad se)"""
import json, os
from PIL import Image, ImageDraw, ImageFont, ImageOps

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FACE = os.path.join(ROOT, "app/src/main/res/drawable-nodpi/jenna_face.jpg")
OUT = os.path.join(ROOT, "app/src/main/assets/1")
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"

# id, text lines, bg rang, chehra zoom, emoji
STICKERS = [
    ("no_no_no",    ["NO NO NO"],                 (255, 209, 220), 1.25, ["😭"]),
    ("chaliye",     ["CHALIYE SHURU", "KARTE HAI"], (198, 231, 255), 1.0, ["😄"]),
    ("arey_yaar",   ["AREY YAAR"],                (255, 236, 190), 1.35, ["🙄"]),
    ("samajh_gaya", ["SAMAJH GAYA"],              (205, 243, 210), 1.1,  ["😌"]),
    ("nahi_yaar",   ["NAHI YAAR"],                (226, 214, 255), 1.45, ["🥺"]),
    ("khana_khaya", ["KHANA KHAYA?"],             (255, 222, 196), 1.05, ["🍽️"]),
    ("so_jao",      ["SO JAO AB"],                (196, 205, 255), 1.2,  ["😴"]),
    ("kaam_ho_gaya",["KAAM HO GAYA"],             (190, 242, 228), 1.0,  ["✅"]),
    ("sach_me",     ["SACH ME?"],                 (255, 205, 235), 1.5,  ["😲"]),
    ("pakka",       ["PAKKA PAKKA"],              (255, 240, 170), 1.15, ["🤝"]),
]

def face_crop(zoom):
    im = Image.open(FACE).convert("RGB")
    w, h = im.size
    cw = int(w / zoom)
    x = (w - cw) // 2
    y = max(0, int(h * 0.02))
    return im.crop((x, y, x + cw, y + cw))

def fit_font(lines, max_w, start=92):
    size = start
    while size > 30:
        f = ImageFont.truetype(FONT, size)
        d = ImageDraw.Draw(Image.new("RGB", (8, 8)))
        if all(d.textlength(t, font=f) + 16 <= max_w for t in lines):
            return f
        size -= 4
    return ImageFont.truetype(FONT, size)

def make(sid, lines, bg, zoom):
    S = 512
    canvas = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(canvas)
    d.rounded_rectangle([6, 6, S - 6, S - 6], radius=56, fill=bg + (255,))
    face = face_crop(zoom).resize((440, 330), Image.LANCZOS)
    mask = Image.new("L", face.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, face.width, face.height], radius=44, fill=255)
    canvas.paste(face, ((S - face.width) // 2, 26), mask)
    font = fit_font(lines, S - 36)
    lh = font.size + 8
    y = S - 24 - lh * len(lines)
    for t in lines:
        d.text((S // 2, y), t, font=font, anchor="ma",
               fill=(255, 255, 255, 255), stroke_width=9, stroke_fill=(20, 20, 28, 255))
        y += lh
    path = os.path.join(OUT, sid + ".webp")
    for q in (82, 72, 62, 52, 42):
        canvas.save(path, "WEBP", quality=q, method=6)
        if os.path.getsize(path) < 100_000:
            break
    return path

def main():
    os.makedirs(OUT, exist_ok=True)
    entries = []
    for sid, lines, bg, zoom, emojis in STICKERS:
        p = make(sid, lines, bg, zoom)
        print(sid, os.path.getsize(p))
        entries.append({"image_file": sid + ".webp", "emojis": emojis})
    tray = Image.open(FACE).convert("RGB").resize((96, 96), Image.LANCZOS)
    tray.save(os.path.join(OUT, "tray.png"))
    contents = {
        "android_play_store_link": "",
        "ios_app_store_link": "",
        "sticker_packs": [{
            "identifier": "1",
            "name": "Jenna Meme",
            "publisher": "Jenna",
            "tray_image_file": "tray.png",
            "publisher_email": "",
            "publisher_website": "",
            "privacy_policy_website": "",
            "license_agreement_website": "",
            "image_data_version": "1",
            "avoid_cache": False,
            "animated_sticker_pack": False,
            "stickers": entries,
        }],
    }
    with open(os.path.join(ROOT, "app/src/main/assets/contents.json"), "w") as f:
        json.dump(contents, f, indent=2, ensure_ascii=False)
    print("tray", os.path.getsize(os.path.join(OUT, "tray.png")))

if __name__ == "__main__":
    main()
