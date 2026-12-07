#!/usr/bin/env python3
"""v2.32: render the timelapse HUD (LapseRecorder.drawFrame + LapseHud + LapseLayout) on REAL bot screenshots, so the
burned-in text can be judged as it will look at speed — without a phone.

usage: python3 lapse_preview.py <frames dir of an exported log> <out dir> [speed ...]
  frames dir: the log zip's frames/ (fNN_HHMMSS_mmm_kind.jpg + .txt with "total=N" and "levelmem: Lxx tryN")
  writes, per speed: lapse_<speed>x.mp4 (H.264, 30 fps, 720 px wide like the phone) and a few PNG stills; and
  hud_check.txt: text sizes in px, how long each remaining-cubes value stays on screen, card hold.
Mirrors the Kotlin constants below — keep them in step with LapseLayout / LapseHud / LapseSettings.
Needs Pillow and ffmpeg. The export's screenshots are 240 px wide, so the GAME looks soft; the HUD is drawn at 720.
"""
import glob
import os
import re
import subprocess
import sys

from PIL import Image, ImageDraw, ImageFont

# ---- LapseLayout (Lapse.kt)
MARGIN, LABEL_SIZE, REMAIN_SIZE, BANNER_SIZE, BAR_H = 0.022, 0.052, 0.074, 0.088, 0.012
STROKE, BOX_ALPHA, BOX_PAD, BANNER_Y = 0.16, 165, 0.30, 0.30
# ---- LapseSettings defaults
FPS, HOLD_S, WIDTH = 30, 1.5, 720
# Roboto (Typeface.DEFAULT_BOLD) font metrics, used by Paint.getFontMetrics for the box size
ASCENT, DESCENT = 0.928, 0.244
FONT = '/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc'


def font(size):
    for idx in range(10):
        f = ImageFont.truetype(FONT, int(round(size)), index=idx)
        if f.getname()[0] == 'Noto Sans CJK TC':
            return f
    return ImageFont.truetype(FONT, int(round(size)))


def label(img, text, size, x, top, right, box_rgba=(16, 16, 24, BOX_ALPHA)):
    """LapseRecorder.label: outlined white text on a dark rounded box; x = right edge when [right]"""
    f = font(size)
    tw = f.getlength(text)
    pad = size * BOX_PAD
    bh = (ASCENT + DESCENT) * size + pad
    left = x - tw - 2 * pad if right else x
    over = Image.new('RGBA', img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(over)
    d.rounded_rectangle([left, top, left + tw + 2 * pad, top + bh], radius=size * 0.25, fill=box_rgba)
    base = top + pad / 2 + ASCENT * size
    d.text((left + pad, base), text, font=f, anchor='ls', fill=(255, 255, 255, 255),
           stroke_width=max(1, int(round(size * STROKE / 2))), stroke_fill=(0, 0, 0, 255))
    img.alpha_composite(over)
    return (left, top, left + tw + 2 * pad, top + bh)


def shots(d):
    out = []
    for jp in sorted(glob.glob(os.path.join(d, 'f*_*.jpg'))):
        m = re.match(r'f\d+_(\d\d)(\d\d)(\d\d)_(\d{3})_(\w+)\.jpg$', os.path.basename(jp))
        if not m:
            continue
        t = int(m.group(1)) * 3600 + int(m.group(2)) * 60 + int(m.group(3)) + int(m.group(4)) / 1000
        total, level, attempt = -1, '', 0
        tx = jp[:-4] + '.txt'
        if os.path.exists(tx):
            s = open(tx, encoding='utf-8', errors='replace').read()
            mt = re.search(r'total=(\d+)', s)
            ml = re.search(r'levelmem: (L\d+) try(\d+)', s)
            if mt:
                total = int(mt.group(1))
            if ml:
                level, attempt = ml.group(1), int(ml.group(2))
        out.append((t, jp, total, level, attempt, m.group(5)))
    return sorted(out)                                # the export's fNN numbering is a ring: sort by time


def render(seq, speed, out_dir):
    t0, t1 = seq[0][0], seq[-1][0]
    first = next((s for s in seq if s[2] >= 0), seq[0])
    level, attempt, total0 = first[3], first[4], max(s[2] for s in seq if s[2] >= 0)
    hold_frames = max(1, round(FPS * 0.5))           # LapseHud.minHoldFrames
    card_frames = int(HOLD_S * FPS)
    n_play = int((t1 - t0) * FPS / speed) + 1
    frames_dir = os.path.join(out_dir, 'f%dx' % speed)
    os.makedirs(frames_dir, exist_ok=True)
    shown, shown_at, last_remain = -1, -10 ** 9, -1
    runs, cur = [], None                               # (value, frames on screen)
    k = 0
    stills = []

    def frame(img_path, remain, banner=None, col=None):
        nonlocal k, shown, shown_at, cur
        bg = Image.open(img_path).convert('RGBA')
        w = WIDTH
        h = int(w * bg.height / bg.width) // 16 * 16
        img = bg.resize((w, h), Image.BICUBIC)
        m = w * MARGIN
        bh = w * BAR_H
        d = ImageDraw.Draw(img)
        d.rectangle([0, 0, w, bh], fill=(0, 0, 0, 144))
        prog = 0 if total0 <= 0 or remain < 0 else min(1, max(0, 1 - remain / total0))
        d.rectangle([0, 0, w * prog, bh], fill=(0x30, 0xD0, 0x60, 255))
        lab = '%s · 第%d次' % (level, attempt) if attempt > 0 else level
        boxes = {'label': label(img, lab, w * LABEL_SIZE, m, bh + m, False)}
        if remain >= 0 and (shown < 0 or k - shown_at >= hold_frames or remain == 0):
            shown, shown_at = remain, k
        if shown >= 0:
            boxes['remain'] = label(img, '剩 %d' % shown, w * REMAIN_SIZE, w - m, bh + m, True)
            if cur is None or cur[0] != shown:
                cur = [shown, 0]
                runs.append(cur)
            cur[1] += 1
        if banner:
            size = w * BANNER_SIZE
            tw = font(size).getlength(banner)
            boxes['banner'] = label(img, banner, size, (w - tw) / 2 - size * BOX_PAD, h * BANNER_Y, False, col)
        img.convert('RGB').save(os.path.join(frames_dir, '%05d.png' % k))
        k += 1
        return img, boxes

    # level-start card (held), then the play, then a loss card on the last shot (log: out of space at 15:06)
    for _ in range(card_frames):
        img, boxes = frame(seq[0][1], seq[0][2], '%s 第%d次 開始' % (level, attempt), (0x20, 0x50, 0xC0, 0xE0))
    stills.append(('card_start', img, boxes))
    j = 0
    for i in range(n_play):
        t = t0 + i * speed / FPS
        while j + 1 < len(seq) and seq[j + 1][0] <= t:
            j += 1
        if seq[j][2] >= 0:
            last_remain = seq[j][2]
        img, boxes = frame(seq[j][1], last_remain)
        if i in (n_play // 3, 2 * n_play // 3):
            stills.append(('play_%d' % i, img, boxes))
    for _ in range(card_frames):
        img, boxes = frame(seq[-1][1], last_remain, '失敗 · 沒有空位', (0xC0, 0x28, 0x28, 0xE0))
    stills.append(('card_loss', img, boxes))
    mp4 = os.path.join(out_dir, 'lapse_%dx.mp4' % speed)
    subprocess.run(['ffmpeg', '-v', 'error', '-y', '-framerate', str(FPS), '-i', os.path.join(frames_dir, '%05d.png'),
                    '-c:v', 'libx264', '-preset', 'veryfast', '-pix_fmt', 'yuv420p', '-crf', '23', mp4], check=True)
    for name, img, _ in stills:
        img.convert('RGB').save(os.path.join(out_dir, 'still_%dx_%s.png' % (speed, name)))
    vals = [r for r in runs if r[1] > 0]
    shortest = min(r[1] for r in vals[1:-1]) if len(vals) > 2 else (vals[0][1] if vals else 0)
    return {'speed': speed, 'frames': k, 'video_s': k / FPS, 'real_s': t1 - t0, 'values': len(vals),
            'shortest_value_s': shortest / FPS, 'changes_per_s': (len(vals) - 1) / max(1e-9, n_play / FPS),
            'boxes': stills[1][2]}


def main():
    src, out = sys.argv[1], sys.argv[2]
    speeds = [int(s) for s in sys.argv[3:]] or [30, 60]
    os.makedirs(out, exist_ok=True)
    seq = shots(src)
    if not seq:
        sys.exit('no fNN_HHMMSS_mmm_kind.jpg screenshots in ' + src)
    w = WIDTH
    rep = ['screenshots %d over %.0f s real time' % (len(seq), seq[-1][0] - seq[0][0]),
           'text cap height ~0.72 x size; sizes at %d px wide: label %.0f px, remaining %.0f px, card %.0f px'
           % (w, w * LABEL_SIZE, w * REMAIN_SIZE, w * BANNER_SIZE),
           'on a 6.5-inch 1080x2400 screen showing the video full width (x1.5): remaining digits ~%.1f mm tall'
           % (w * REMAIN_SIZE * 0.72 * 1.5 / (2400 / 147.0))]      # 147 mm = screen height of a 6.5" 20:9 phone
    for s in speeds:
        r = render(seq, s, out)
        rep.append('%dx: %d frames = %.1f s video for %.0f s of play; remaining-cubes value changed %.1f x per video second, '
                   'shortest value on screen %.2f s; cards %.1f s; HUD boxes %s'
                   % (s, r['frames'], r['video_s'], r['real_s'], r['changes_per_s'], r['shortest_value_s'], HOLD_S,
                      {k: tuple(int(v) for v in b) for k, b in r['boxes'].items()}))
    open(os.path.join(out, 'hud_check.txt'), 'w').write('\n'.join(rep) + '\n')
    print('\n'.join(rep))


if __name__ == '__main__':
    main()
