#!/usr/bin/env python3
"""Render frames recorded by record-panes.py into an MP4 (real time, 1920x1080).

usage: render-video.py <frames.jsonl> <out.mp4> [font.ttf]

Each frame is drawn from the captured terminal text and its SGR colours, panes placed
at their tmux coordinates, with a banner carrying the wall clock, the elapsed time and
the lab phase. Frames keep their recorded timestamps: the video runs in real time.
"""
import json
import re
import subprocess
import sys
import time

from PIL import Image, ImageDraw, ImageFont

W, H = 1920, 1080
BANNER = 56
BG = (18, 20, 26)
FG = (215, 218, 224)
BASE16 = [(40, 42, 54), (230, 80, 80), (90, 210, 120), (230, 200, 90), (100, 150, 240), (200, 110, 220),
          (90, 200, 210), (200, 200, 200), (110, 110, 120), (255, 110, 110), (120, 240, 150), (255, 230, 120),
          (130, 180, 255), (230, 140, 250), (120, 230, 240), (255, 255, 255)]
SGR = re.compile(r"\x1b\[([0-9;]*)m")
PHASE_COLOURS = {"KILL": (230, 80, 80), "TAKEOVER": (230, 200, 90), "STEADY": (90, 210, 120)}


def xterm256(n):
    if n < 16:
        return BASE16[n]
    if n < 232:
        n -= 16
        steps = [0, 95, 135, 175, 215, 255]
        return steps[n // 36], steps[(n // 6) % 6], steps[n % 6]
    v = 8 + (n - 232) * 10
    return v, v, v


def apply_sgr(params, style):
    codes = [int(c) if c else 0 for c in params.split(";")] if params else [0]
    i = 0
    while i < len(codes):
        c = codes[i]
        if c == 0:
            style.update(fg=FG, bg=None, bold=False, reverse=False)
        elif c == 1:
            style["bold"] = True
        elif c == 22:
            style["bold"] = False
        elif c == 7:
            style["reverse"] = True
        elif c == 27:
            style["reverse"] = False
        elif 30 <= c <= 37:
            style["fg"] = BASE16[c - 30 + (8 if style["bold"] else 0)]
        elif 90 <= c <= 97:
            style["fg"] = BASE16[c - 90 + 8]
        elif c == 39:
            style["fg"] = FG
        elif 40 <= c <= 47:
            style["bg"] = BASE16[c - 40]
        elif 100 <= c <= 107:
            style["bg"] = BASE16[c - 100 + 8]
        elif c == 49:
            style["bg"] = None
        elif c in (38, 48) and i + 1 < len(codes):
            key = "fg" if c == 38 else "bg"
            if codes[i + 1] == 5 and i + 2 < len(codes):
                style[key] = xterm256(codes[i + 2])
                i += 2
            elif codes[i + 1] == 2 and i + 4 < len(codes):
                style[key] = tuple(codes[i + 2:i + 5])
                i += 4
        i += 1


def runs(line):
    """Split one captured line into (text, fg, bg) runs."""
    style = {"fg": FG, "bg": None, "bold": False, "reverse": False}
    pos = 0
    for m in SGR.finditer(line):
        if m.start() > pos:
            yield line[pos:m.start()], dict(style)
        apply_sgr(m.group(1), style)
        pos = m.end()
    if pos < len(line):
        yield line[pos:], dict(style)


def main():
    frames_path, out_path = sys.argv[1], sys.argv[2]
    font_path = sys.argv[3] if len(sys.argv) > 3 else "/usr/share/fonts/TTF/JetBrainsMonoNerdFontMono-Regular.ttf"
    frames = [json.loads(l) for l in open(frames_path)]
    if not frames:
        sys.exit("no frames")
    cols = max(p["left"] + p["width"] for p in frames[0]["panes"])
    rows = max(p["top"] + p["height"] for p in frames[0]["panes"])
    cw = W / cols
    ch = (H - BANNER) / rows
    size = 8
    while True:  # largest font whose advance fits the cell
        f = ImageFont.truetype(font_path, size + 1)
        if f.getlength("M") > cw or (f.getbbox("Mg")[3] - f.getbbox("Mg")[1]) > ch:
            break
        size += 1
    font = ImageFont.truetype(font_path, size)
    banner_font = ImageFont.truetype(font_path, 26)
    t0 = frames[0]["t"]
    fps = max(1, round(1 / max(0.05, (frames[-1]["t"] - t0) / max(1, len(frames) - 1))))
    enc = subprocess.Popen(["ffmpeg", "-y", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
                            "-s", f"{W}x{H}", "-r", str(fps), "-i", "-", "-c:v", "libx264", "-preset",
                            "medium", "-crf", "22", "-pix_fmt", "yuv420p", "-r", "10", out_path],
                           stdin=subprocess.PIPE)
    for fr in frames:
        img = Image.new("RGB", (W, H), BG)
        d = ImageDraw.Draw(img)
        phase = fr.get("phase", "")
        colour = next((c for k, c in PHASE_COLOURS.items() if k in phase), FG)
        d.rectangle([0, 0, W, BANNER - 4], fill=(30, 33, 42))
        clock = time.strftime("%H:%M:%S", time.localtime(fr["t"])) + f".{int((fr['t'] % 1) * 10)}"
        d.text((16, 12), f"{clock}   T+{fr['t'] - t0:6.1f}s", font=banner_font, fill=FG)
        d.text((520, 12), phase, font=banner_font, fill=colour)
        for p in fr["panes"]:
            x0, y0 = p["left"] * cw, BANNER + p["top"] * ch
            if p["top"] > 0 or p["left"] > 0:
                d.rectangle([x0 - 2, y0 - 2, x0 + p["width"] * cw + 1, y0 + p["height"] * ch + 1],
                            outline=(70, 75, 90))
            d.text((x0 + 4, y0 - ch if p["top"] > 0 else y0), "", font=font)
            for r, line in enumerate(fr["text"].split("\n")[:p["height"]] if "text" in fr else
                                     p["text"].split("\n")[:p["height"]]):
                x = x0
                y = y0 + r * ch
                for text, st in runs(line):
                    fg, bg = st["fg"], st["bg"]
                    if st["reverse"]:
                        fg, bg = (bg or BG), fg
                    width = len(text) * cw
                    if bg is not None:
                        d.rectangle([x, y, x + width, y + ch], fill=bg)
                    d.text((x, y), text, font=font, fill=fg)
                    x += width
        enc.stdin.write(img.tobytes())
    enc.stdin.close()
    enc.wait()
    print(f"{out_path}: {len(frames)} frames, {frames[-1]['t'] - t0:.1f}s real time, font {size}px")


if __name__ == "__main__":
    main()
