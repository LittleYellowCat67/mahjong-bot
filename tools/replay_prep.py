#!/usr/bin/env python3
"""Prepare an exported JellyBot log zip (v2.03+) for ReplayTest.

usage: python3 replay_prep.py <log.zip or extracted dir> <out dir>

Writes <out>/<incident>/NNNNNN.raw (frames upscaled x3 to 1080x2400, big-endian int w, int h, RGB bytes),
<out>/<incident>/index.tsv (frameId, epoch ms, kind) and <out>/trace.jsonl (all trace lines, merged).
Frame times come from the file names (HHMMSS_mmm) on the log's date.
"""
import sys, os, re, struct, zipfile, tempfile, datetime
from PIL import Image

src, out = sys.argv[1], sys.argv[2]
if src.endswith('.zip'):
    tmp = tempfile.mkdtemp(); zipfile.ZipFile(src).extractall(tmp); src = tmp
os.makedirs(out, exist_ok=True)
sess = open(os.path.join(src, 'device.txt')).read()
m = re.search(r'session=(\d{8})_', sess)
day = datetime.datetime.strptime(m.group(1), '%Y%m%d') if m else datetime.datetime(2026, 1, 1)
# one trace file per session (frame ids restart at 1 in every session)
td = os.path.join(src, 'trace')
sessions = {}
for f in sorted(os.listdir(td)) if os.path.isdir(td) else []:
    ses = f.rsplit('_', 1)[0]            # 20261202_085605
    sessions.setdefault(ses, []).append(f)
for ses, fs in sessions.items():
    with open(os.path.join(out, 'trace_%s.jsonl' % ses), 'w') as tf:
        for f in sorted(fs): tf.write(open(os.path.join(td, f)).read())
# level memory: the stored JSON at export time, and the per-frame pointer lines of the full log
import json, shutil
for jf in ('levelmem.json', 'lessons.json', 'device.txt'):
    if os.path.exists(os.path.join(src, jf)): shutil.copy(os.path.join(src, jf), os.path.join(out, jf))
# v2.32: lines may carry a level letter and a [L18#3 d42] context after the time stamp (BotLog v2.32)
memline = re.compile(r'^(\d\d):(\d\d):(\d\d)\.(\d{3}) (?:[DIWE] (?:\[[^\]]*\] |\| ))?levelmem: (L\d+) try(\d+) ptr=\[([\d, ]*)\]')
memtl = []   # (epoch ms, level, try, ptr)
ld = os.path.join(src, 'logs')
for f in sorted(os.listdir(ld)) if os.path.isdir(ld) else []:
    for line in open(os.path.join(ld, f), errors='replace'):
        mm = memline.match(line)
        if mm:
            t = day.replace(hour=int(mm.group(1)), minute=int(mm.group(2)), second=int(mm.group(3)), microsecond=int(mm.group(4)) * 1000)
            memtl.append((int(t.timestamp() * 1000), mm.group(5), mm.group(6), mm.group(7).replace(' ', '')))
memtl.sort()
import bisect
memt = [m[0] for m in memtl]
def mem_at(ms):
    i = bisect.bisect_right(memt, ms) - 1
    return memtl[i][1:] if i >= 0 and ms - memtl[i][0] < 600000 else ('', '', '')
ses_start = sorted((datetime.datetime.strptime(s, '%Y%m%d_%H%M%S'), s) for s in sessions)
inc = os.path.join(src, 'incidents')
for d in sorted(os.listdir(inc)) if os.path.isdir(inc) else []:
    od = os.path.join(out, d); os.makedirs(od, exist_ok=True)
    rows = []
    for f in sorted(os.listdir(os.path.join(inc, d))):
        mm = re.match(r'f(\d{6})_(\d{6})_(\d{3})_(pre|event|post)\.jpg', f)
        if not mm: continue
        fid = int(mm.group(1)); hms = mm.group(2); ms = int(mm.group(3))
        t = day.replace(hour=int(hms[:2]), minute=int(hms[2:4]), second=int(hms[4:6]), microsecond=ms * 1000)
        im = Image.open(os.path.join(inc, d, f)).convert('RGB').resize((1080, 2400), Image.LANCZOS)
        open(os.path.join(od, '%06d.raw' % fid), 'wb').write(struct.pack('>ii', 1080, 2400) + im.tobytes())
        rows.append((fid, int(t.timestamp() * 1000), mm.group(4)))
    if rows:
        t0 = datetime.datetime.fromtimestamp(rows[0][1] / 1000)
        cand = [s for (st, s) in ses_start if st <= t0]
        if cand: open(os.path.join(od, 'session.txt'), 'w').write(cand[-1])
    with open(os.path.join(out, 'trace.jsonl'), 'a'): pass
    with open(os.path.join(od, 'index.tsv'), 'w') as fo:
        # v2.08 logs: the trace row itself has the level, attempt and column pointers
        tmem = {}
        ses = open(os.path.join(od, 'session.txt')).read().strip() if os.path.exists(os.path.join(od, 'session.txt')) else ''
        tp = os.path.join(out, 'trace_%s.jsonl' % ses)
        if ses and os.path.exists(tp):
            for line in open(tp):
                if '"ptr":[' not in line: continue
                try:
                    o = json.loads(line)
                    if o.get('lvl'): tmem[o['f']] = (o['lvl'], str(o.get('att', '')), ','.join(str(x) for x in o['ptr']))
                except Exception: pass
        for r in rows: fo.write('%d\t%d\t%s\t%s\t%s\t%s\n' % (r + (tmem.get(r[0]) or mem_at(r[1]))))
    print(d, len(rows), 'frames')
