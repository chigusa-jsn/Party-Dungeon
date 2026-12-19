"""ブロックのモデルで、同じ場所・同じ向きに面が2枚重なっている所（ちらつき＝Zファイティング）を直す。
小さいほうの箱の、その面を 0.02 だけ外へ出す。床に接する下の面（y=0 の down）はそのまま。

python3 tools/fix_zfight.py <models/block フォルダ> [...]
"""
import glob
import itertools
import json
import os
import sys

AX = {'north': (2, False), 'south': (2, True), 'west': (0, False), 'east': (0, True), 'down': (1, False), 'up': (1, True)}
EPS = 0.02


def faces(els):
    out = []
    for i, e in enumerate(els):
        if e.get('rotation') and e['rotation'].get('angle', 0) != 0:
            continue
        f, t = e['from'], e['to']
        for k in e.get('faces', {}):
            ax, hi = AX[k]
            pos = t[ax] if hi else f[ax]
            o = [j for j in range(3) if j != ax]
            out.append((i, k, ax, pos, (f[o[0]], t[o[0]], f[o[1]], t[o[1]])))
    return out


def vol(e):
    f, t = e['from'], e['to']
    return abs((t[0] - f[0]) * (t[1] - f[1]) * (t[2] - f[2]))


def fix(els):
    n = 0
    for _ in range(200):
        hit = None
        fs = faces(els)
        for a, b in itertools.combinations(fs, 2):
            if a[0] == b[0] or a[1] != b[1] or abs(a[3] - b[3]) > 1e-4:
                continue
            if a[1] == 'down' and abs(a[3]) < 1e-4:
                continue
            ra, rb = a[4], b[4]
            w = min(ra[1], rb[1]) - max(ra[0], rb[0])
            h = min(ra[3], rb[3]) - max(ra[2], rb[2])
            if w > 0.01 and h > 0.01:
                hit = (a, b)
                break
        if not hit:
            break
        a, b = hit
        i = a[0] if vol(els[a[0]]) <= vol(els[b[0]]) else b[0]
        ax, hi = AX[a[1]]
        e = els[i]
        if hi:
            e['to'][ax] = round(e['to'][ax] + EPS, 4)
        else:
            e['from'][ax] = round(e['from'][ax] - EPS, 4)
        n += 1
    return n


def main(dirs):
    total = 0
    for d in dirs:
        for p in sorted(glob.glob(os.path.join(d, '*.json'))):
            m = json.load(open(p, encoding='utf-8'))
            if 'elements' not in m:
                continue
            n = fix(m['elements'])
            if n:
                with open(p, 'w', encoding='utf-8') as fh:
                    json.dump(m, fh, ensure_ascii=False, indent=1)
                total += n
                print(f'{os.path.basename(p)}: {n}')
    print('直した面:', total)


if __name__ == '__main__':
    main(sys.argv[1:])
