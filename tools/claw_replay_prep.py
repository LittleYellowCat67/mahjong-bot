#!/usr/bin/env python3
"""v2.32: extract every Claw-view read of one level from an exported JellyBot log (logs/*.txt) for ClawReplayTest.

usage: python3 claw_replay_prep.py <extracted log dir> <level, e.g. L18> <out.tsv>

Output (tab separated):
  #clusters  <hex:count ...>          board colours and cube counts of the level (first board print)
  #front     <x:hex:ammo ...>         deck front row at the level's first frame
  claw <time> <ptr a,b,c,d> <x-share> <numbers read>/<entries> <claw deck string> <ropes string>

The pointer state of a read: the deck pointers LevelMemory had when the read was absorbed.
  * normally the last "levelmem: <level> tryN ptr=[...]" line before the read;
  * BUT a read after a "restart: Restart" tap or a "WIN" and before the next pointer line belongs to the NEXT attempt /
    level: the bot calls LevelMemory.begin() (pointers 0) on the first game frame and peeks with the Claw right away,
    before that frame's pointer line is printed (the peek returns early). v2.32 first version of this script gave those
    reads the old attempt's pointers (13 L18 level-start peeks written 2–22 rows deep in the replay) and dropped the
    level's very first peek (it comes before the level's first pointer line).
Works with both the pre-v2.32 line format and the v2.32 one (level letter + [ctx] after the time stamp).
"""
import os
import re
import sys

LINE = re.compile(r'^(\d\d:\d\d:\d\d\.\d{3}) (?:[DIWE] (?:\[[^\]]*\] |\| ))?(.*)$')
PTR = re.compile(r'levelmem: (\S+) try(\d+) ptr=\[([\d, ]*)\]')


def lines(d):
    ld = os.path.join(d, 'logs')
    for f in sorted(os.listdir(ld)):
        if f.endswith('.txt'):
            with open(os.path.join(ld, f), encoding='utf-8', errors='replace') as fh:
                for ln in fh:
                    m = LINE.match(ln.rstrip('\n'))
                    if m:
                        yield m.group(1), m.group(2)


def main():
    d, level, out = sys.argv[1], sys.argv[2], sys.argv[3]
    started = False                 # the first pointer line of the level has been seen
    cur = None                      # (level, try, [ptr]) of the last pointer line
    clusters, front = [], None
    rows, buf = [], []              # buf: reads since the last pointer line, with "after a restart / win" flags
    boundary = False
    pending = None                  # (time, x-share) waiting for its "claw deck:" line
    grab_clusters = False
    moved_to_new = 0
    for t, body in lines(d):
        m = PTR.search(body)
        if m:
            lv, tr, p = m.group(1), int(m.group(2)), [int(v) for v in m.group(3).replace(' ', '').split(',') if v != '']
            new_attempt = cur is None or lv != cur[0] or tr != cur[1] or any(a < b for a, b in zip(p, cur[2]))
            for r, after in buf:
                if after and new_attempt:
                    if lv == level:
                        r[1] = ','.join('0' for _ in p)
                        rows.append(r)
                        moved_to_new += 1
                elif cur is not None and cur[0] == level:
                    r[1] = ','.join(map(str, cur[2]))
                    rows.append(r)
            buf, boundary = [], False
            cur = (lv, tr, p)
            if lv == level:
                started = True
            continue
        if body.startswith('restart: Restart') or body.startswith('WIN'):
            boundary = True
        if not started:
            # first frame of the level: board clusters and the deck front are printed before its first pointer line
            if body.startswith('board ') and 'total=' in body:
                grab_clusters = True
                clusters = []
                continue
            if grab_clusters:
                cm = re.match(r'\s*[A-Z]: (#[0-9a-f]{6}) n=(\d+)', body)
                if cm:
                    clusters.append(cm.group(1) + ':' + cm.group(2))
                    continue
                grab_clusters = False
            dm = re.match(r'deck=\[(.*)\]$', body)
            if dm:
                front = ' '.join('%s:%s:%s' % (x, c, a) for x, c, a in re.findall(r'D0\d\((\d+),\d+\)(#[0-9a-f]{6}) a=(-?\d+|\?)', dm.group(1)))
        pm = re.match(r'claw view panel=([\d.]+) x=([\d.]+)', body)
        if pm:
            pending = [t, pm.group(2)]
            continue
        cm = re.match(r'claw deck: (.*)$', body)
        if cm and pending is not None:
            deck = cm.group(1)
            entries = re.findall(r'#[0-9a-f]{6}:(-?\d+|\?)', deck)
            n_entries = sum(1 for a in entries if a != '-1')
            n_read = sum(1 for a in entries if a not in ('?', '-1'))
            buf.append(([pending[0], None, pending[1], '%d/%d' % (n_read, n_entries), deck, ''], boundary))
            pending = None
            continue
        rm = re.match(r'claw ropes: (.*)$', body)
        if rm and buf and buf[-1][0][5] == '':
            buf[-1][0][5] = rm.group(1).strip() or '-'
    if cur is not None and cur[0] == level:                     # reads after the last pointer line
        for r, after in buf:
            if not after:
                r[1] = ','.join(map(str, cur[2]))
                rows.append(r)
    with open(out, 'w') as fo:
        fo.write('#clusters\t' + ' '.join(clusters) + '\n')
        fo.write('#front\t' + (front or '') + '\n')
        for r in rows:
            fo.write('claw\t' + '\t'.join(x if x else '-' for x in r) + '\n')
    print('%d claw reads of %s (%d of them level-start peeks of a new attempt, pointers 0), %d clusters, front %s'
          % (len(rows), level, moved_to_new, len(clusters), front))


if __name__ == '__main__':
    main()
