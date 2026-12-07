#!/usr/bin/env python3
"""v2.32: true deck position of every settled Claw read, per column, by chaining the reads of an attempt.

usage: python3 claw_truth.py claw.tsv truth.tsv          (claw.tsv from tools/claw_replay_prep.py)

Same rule as LevelMemory's chain anchoring (keep the two in step):
  * the deck order never changes within an attempt and the Claw view shows every column from its real front;
  * a column's chain starts at the first settled read of the attempt whose pointer is still 0 and whose first row is the
    front seen at the start of the level (#front) -> true position 0;
  * between two settled reads the column moved by the unique shift s >= 0 that lines the new read up with the last one
    (row k now = row k+s then: colour within L1 60, equal numbers where both are known, >= 2 rows overlapping);
  * no shift or several -> the chain of that column ends for the attempt (position unknown, -1);
  * a new attempt = some pointer went down, or all pointers are back to 0.
Output per read (index among the claw rows that have columns): the 4 true positions.
NOTE: the phone's chain anchoring uses this same rule, so "pointer vs truth" is only a consistency check for it; the fair
test is ClawReplayTest's held-out one (memory of the earlier attempts vs the reads of the next attempt).
"""
import sys

XS = [173, 298, 423, 548]


def num(s):
    try:
        return int(s)
    except ValueError:
        return None                                         # '?' / '-' = no number read


def parse(path):
    reads, front = [], {}
    for line in open(path):
        p = line.rstrip('\n').split('\t')
        if p[0] == '#front':
            for i, part in enumerate(p[1].split(' ')):
                x, c, a = part.split(':')
                front[i] = (tuple(int(c[k:k + 2], 16) for k in (1, 3, 5)), num(a))
            continue
        if p[0] != 'claw' or p[5] == '-':
            continue
        nr, ne = map(int, p[4].split('/'))
        settled = float(p[3]) >= 0.55 and (ne == 0 or nr * 2 >= ne)
        cols = {}
        for part in p[5].split('|'):
            x, rest = part.strip().split(' ', 1)
            cols[int(x[1:])] = [(tuple(int(e.split(':')[0][i:i + 2], 16) for i in (1, 3, 5)), num(e.split(':')[1]))
                                for e in rest.split(',')]
        reads.append((p[1], list(map(int, p[2].split(','))), settled, cols))
    return reads, front


def same(a, b):
    (ca, aa), (cb, ab) = a, b
    return sum(abs(x - y) for x, y in zip(ca, cb)) < 60 and (aa is None or ab is None or aa == ab)


def shift(r1, r2):
    found = None
    for s in range(len(r1)):
        ov = min(len(r1) - s, len(r2))
        if ov < 2:
            break
        if all(same(r1[k + s], r2[k]) for k in range(ov)):
            if found is not None:
                return None
            found = s
    return found


def main():
    reads, front = parse(sys.argv[1])
    IDLE, LIVE, BROKEN = 0, 1, 2
    state, pos, last = [IDLE] * 4, [0] * 4, [None] * 4
    prev_ptr = None
    out = []
    for i, (t, ptr, settled, cols) in enumerate(reads):
        if prev_ptr is not None and (any(a < b for a, b in zip(ptr, prev_ptr)) or (sum(ptr) == 0 and sum(prev_ptr) > 0)):
            state, pos, last = [IDLE] * 4, [0] * 4, [None] * 4      # a new attempt
        prev_ptr = ptr
        truth = [-1] * 4
        if settled:
            for c, x in enumerate(XS):
                rows = cols.get(x)
                if not rows:
                    continue
                p = None
                if state[c] == IDLE:
                    if ptr[c] == 0 and c in front and same(front[c], rows[0]):
                        p = 0
                elif state[c] == LIVE:
                    s = shift(last[c], rows)
                    if s is not None:
                        p = pos[c] + s
                if p is None:
                    if state[c] == LIVE:
                        state[c], last[c] = BROKEN, None
                    continue
                state[c], pos[c], last[c] = LIVE, p, rows
                truth[c] = p
        out.append((i, truth))
    with open(sys.argv[2], 'w') as fo:
        for i, tr in out:
            fo.write('%d\t%s\n' % (i, ','.join(map(str, tr))))
    print('%d reads, %d column positions known' % (len(out), sum(1 for _, tr in out for v in tr if v >= 0)))


if __name__ == '__main__':
    main()
