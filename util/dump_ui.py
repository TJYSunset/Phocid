#!/usr/bin/env python3
import re, subprocess, sys, time

OUT = '/tmp/opencode'


def shell(*a):
    return subprocess.run(a, capture_output=True, text=True).stdout


def dump(tag):
    shell('adb', 'shell', 'rm', '-f', '/sdcard/ui.xml')
    shell('adb', 'shell', 'uiautomator', 'dump', '/sdcard/ui.xml')
    x = shell('adb', 'shell', 'cat', '/sdcard/ui.xml')
    p = f'{OUT}/ui_{tag}.xml'
    open(p, 'w', encoding='utf-8', errors='replace').write(x)
    return p


def nodes(p):
    x = open(p, encoding='utf-8', errors='replace').read()
    out = []
    for m in re.finditer(r'<node[^>]*?text="([^"]*)"[^>]*?bounds="(\[[0-9,\]\[]+\])"', x):
        t = m.group(1).strip().replace('&amp;', '&')
        if t:
            nums = [int(v) for v in re.findall(r'\d+', m.group(2))]
            out.append((t, nums))
    return out


def center(nums):
    return (nums[0] + nums[2]) // 2, (nums[1] + nums[3]) // 2


def track_rows(ns):
    rows = []
    for t, n in ns:
        h = n[3] - n[1]
        w = n[2] - n[0]
        if 30 <= h <= 75 and w >= 250 and '\u00b7' in t:
            rows.append((t, n))
    return rows


if __name__ == '__main__':
    tag = sys.argv[1]
    p = dump(tag)
    trs = track_rows(nodes(p))
    for t, n in trs[:14]:
        c = center(n)
        print(f'ROW {t[:56]!r} ' if t else '', n, 'center', c)
EOF