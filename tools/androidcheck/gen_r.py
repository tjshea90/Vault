"""Writes a stand-in R class from app/src/main/res so the app's Kotlin can be type-checked without the Android SDK."""
import os, re, sys
res = sys.argv[1]; out = sys.argv[2]
kinds = {}
def add(k, n): kinds.setdefault(k, set()).add(n.replace('.', '_'))
for d in os.listdir(res):
    base = d.split('-')[0]
    for f in os.listdir(os.path.join(res, d)):
        p = os.path.join(res, d, f)
        name = f.split('.')[0]
        if base in ('drawable', 'mipmap', 'layout', 'menu', 'xml'):
            add(base, name)
        txt = open(p, encoding='utf-8').read()
        for m in re.finditer(r'@\+id/([A-Za-z0-9_]+)', txt): add('id', m.group(1))
        if base == 'values':
            for m in re.finditer(r'<(color|string|style|dimen)\s+name="([^"]+)"', txt): add(m.group(1), m.group(2))
lines = ['package com.tjshea.vault', 'object R {']
i = 0x7f000001
for k, names in sorted(kinds.items()):
    lines.append(f'  object {k} {{')
    for n in sorted(names):
        lines.append(f'    const val {n}: Int = {i}'); i += 1
    lines.append('  }')
lines.append('}')
open(out, 'w').write('\n'.join(lines) + '\n')
