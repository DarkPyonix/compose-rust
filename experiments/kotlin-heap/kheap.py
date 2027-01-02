"""Counts the objects of a running Kotlin/Native 2.4 program on macOS by class.

  DYLD_INSERT_LIBRARIES=$PWD/kheap.dylib KHEAP_OUT=$PWD/run <program>     start it with the library
  uv run kheap.py take <pid> $PWD/run   the program writes its heap to run.1, run.2, ...
  uv run kheap.py show <out> [rows]     classes by bytes, then what the pages hold
  uv run kheap.py diff <a> <b> [rows]   what grew and shrank from a to b
  uv run kheap.py test                  the reader against pages built here

Build the library once: clang -O1 -dynamiclib -o kheap.dylib kheap.c
The program needs its symbols (`_kclass:` names) and must not be signed with the hardened
runtime. Objects that died since the last collection still count, as they still take room.
Bytes are the cells an object takes, its 8 byte collector word included. "(unknown)" is an
object of a class made at run time, which has no symbol.
"""
import bisect, collections, glob, os, re, signal, struct, subprocess, sys, time
FIXED = [k * 1024 for k in (16, 32, 64, 128, 256)]
NEXT = 256 * 1024
STEP = 16 * 1024
u32 = lambda b, a: struct.unpack_from('<I', b, a)[0]
u64 = lambda b, a: struct.unpack_from('<Q', b, a)[0]

def fixed(b, o):
    """(page size, block bytes, live block offsets) of a FixedBlockPage at o, or None."""
    if o + 32 > len(b): return None
    bs, end = u32(b, o + 24), u32(b, o + 28)
    if not 1 <= bs <= 128: return None
    for size in FIXED:
        if end == (size - 32) // 8 // bs * bs and o + size <= len(b): break
    else: return None
    first, last = u32(b, o + 16), u32(b, o + 20); live = []; cell = 0
    while cell < end:
        if not (cell <= first <= last <= end and first % bs == 0): return None
        live += range(cell, first, bs)
        if last >= end: break
        cell = last                          # the last free block names the next free range
        first, last = u32(b, o + 32 + 8 * cell), u32(b, o + 36 + 8 * cell); cell += bs
    return size, bs * 8, [o + 32 + 8 * c for c in live]

def nextfit(b, o):
    if o + NEXT > len(b): return None
    end = (NEXT - 24) // 8; cell = 1; live = []; free = 0
    while cell < end:
        used, n = u32(b, o + 24 + 8 * cell), u32(b, o + 28 + 8 * cell)
        if used > 1 or n < 1: return None
        if used: live.append((o + 32 + 8 * cell, 8 * n))
        cell += n
    return (NEXT, live) if cell == end else None

class Heap:
    def __init__(s, regions, classes, memory):
        s.regions = regions; s.starts = [r for r, _ in regions]; s.memory = memory; s.classes = classes
        s.objects = collections.Counter(); s.bytes = collections.Counter(); s.pages = collections.Counter()
        s.room = collections.Counter(); s.used = collections.Counter(); s.big = []
        for start, size in regions: s.region(memory[start])
    def word(s, address):
        i = bisect.bisect(s.starts, address) - 1
        if i < 0: return None
        start, size = s.regions[i]
        return u64(s.memory[start], address - start) if address + 8 <= start + size else None
    def name(s, header):
        """The class a header names, directly or through the object's extra data."""
        at = header & ~3
        if at in s.classes: return s.classes[at][0]
        if at % 8 == 0 and (inner := s.word(at)) is not None and inner & ~3 in s.classes: return s.classes[inner & ~3][0]
        return None
    def add(s, kind, name, size):
        s.objects[name] += 1; s.bytes[name] += size; s.used[kind] += size
    def region(s, b):
        o = 0
        while o < len(b):
            if p := fixed(b, o):
                size, block, live = p; names = [s.name(u64(b, a + 8)) if block >= 16 else None for a in live]
                kind = 'fixed' if any(names) or not live else 'extra data'
                for n in names: s.add(kind, n or ('(extra object data)' if kind == 'extra data' else '(unknown)'), block)
            elif p := nextfit(b, o):
                kind = 'next fit'; size = NEXT
                for a, n in p[1]:
                    name = s.name(u64(b, a + 8)) or '(unknown)'; s.add(kind, name, n); s.big.append((n, name))
            elif o + 32 <= len(b) and (name := s.name(u64(b, o + 16))):
                each = -next(c[1] for c in s.classes.values() if c[0] == name)
                n = (8 + 16 + each * u32(b, o + 24) + 7) // 8 * 8 if each > 0 else 8 - each
                kind = 'one object'; size = -(-(n + 8) // STEP) * STEP; s.add(kind, name, n); s.big.append((n, name))
            else: kind = '(not read)'; size = STEP
            s.pages[kind] += 1; s.room[kind] += min(size, len(b) - o); o += size

def classes_of(exe, slide):
    """address in the process -> (name, instance size), from the executable's symbols and data."""
    names = re.findall(r'^([0-9a-f]+) \w _kclass:(.*)$', subprocess.run(['nm', exe], capture_output=True, text=True).stdout, re.M)
    assert names, f'{exe} has no class symbols'
    segments = [tuple(int(x, 0) for x in m) for m in re.findall(r'segname \S+\n\s+vmaddr (\S+)\n\s+vmsize (\S+)\n\s+fileoff (\S+)\n\s+filesize (\S+)',
                subprocess.run(['otool', '-l', exe], capture_output=True, text=True).stdout)]
    b = open(exe, 'rb').read(); out = {}
    for a, n in names:
        a = int(a, 16); vm, _, off, _ = next(s for s in segments if s[0] <= a < s[0] + s[1])
        out[a + slide] = (n, struct.unpack_from('<i', b, a - vm + off + 20)[0])
    return out
def load(d):
    lines = open(d + '/regions.txt').read().split('\n'); slide, bad = map(int, lines[0].split()); assert not bad, 'the heap was not written whole'
    regions = []; memory = {}
    with open(d + '/heap.bin', 'rb') as f:
        for start, size in (map(int, l.split()) for l in lines[1:] if l):
            got = f.read(size)
            if regions and sum(regions[-1]) == start: regions[-1] = (regions[-1][0], regions[-1][1] + size); memory[regions[-1][0]] += got
            else: regions.append((start, size)); memory[start] = got
    h = Heap(regions, classes_of(open(d + '/exe').read().strip(), slide), memory)
    known = sum(n for c, n in h.objects.items() if c[0] != '('); assert not h.objects or known, 'no class was recognised: is this the program that was running?'
    return h

M = 1024 * 1024
def show(h, rows):
    print(f"{'MiB':>8} {'objects':>9} {'mean':>8}  class")
    for n, size in h.bytes.most_common(rows): print(f"{size/M:8.3f} {h.objects[n]:9} {size/h.objects[n]:8.0f}  {n}")
    print(f"{sum(h.bytes.values())/M:8.3f} {sum(h.objects.values()):9}           all of {len(h.bytes)} classes\n")
    print(f"{'pages':>6} {'MiB':>8} {'in use':>8}  kind")
    for k in h.pages: print(f"{h.pages[k]:6} {h.room[k]/M:8.3f} {h.used[k]/M:8.3f}  {k}")
    print('\nlargest:', ', '.join(f"{n/1024:.0f} KiB {c}" for n, c in sorted(h.big, reverse=True)[:12]))
def diff(a, b, rows):
    d = {n: b.bytes[n] - a.bytes[n] for n in {*a.bytes, *b.bytes}}
    print(f"{'MiB':>8} {'objects':>9}  class")
    for n in sorted(d, key=lambda n: -abs(d[n]))[:rows]: print(f"{d[n]/M:+8.3f} {b.objects[n]-a.objects[n]:+9}  {n}")
    print(f"{sum(d.values())/M:+8.3f} in all")

def take(pid, prefix):
    """Asks the program for its heap and waits for the folder it writes."""
    seen = set(glob.glob(prefix + '.*')); t = time.time(); os.kill(pid, signal.SIGUSR1)
    while time.time() - t < 20:
        for d in set(glob.glob(prefix + '.*')) - seen:
            if os.path.exists(d + '/regions.txt'):
                exe = subprocess.run(['ps', '-o', 'comm=', '-p', str(pid)], capture_output=True, text=True).stdout.strip()
                open(d + '/exe', 'w').write(exe); return print(f'{d} after {time.time() - t:.2f} s')
        time.sleep(0.02)
    sys.exit('no heap was written: was the program started with the library and KHEAP_OUT?')

def test():
    base = 0x7000000000; C = {0x1000: ('Point', 24), 0x2000: ('kotlin.ByteArray', -1)}
    p = bytearray(NEXT); bs = 4; end = (NEXT - 32) // 8 // bs * bs             # blocks of 32 bytes
    struct.pack_into('<IIII', p, 16, 2 * bs, 3 * bs, bs, end)                  # free: blocks 2 and 3
    struct.pack_into('<II', p, 32 + 8 * 3 * bs, 5 * bs, end)                   # then everything from block 5
    for i in (0, 1, 4): struct.pack_into('<Q', p, 32 + 32 * i + 8, 0x1000)
    struct.pack_into('<Q', p, 32 + 32 * 4 + 8, base + NEXT + 32 + 8 * 1 + 8 + 100 * 8 + 1)
    struct.pack_into('<Q', p, 32 + 32 * 7 + 8, 0x1000)                         # stale words in a free block
    n = bytearray(NEXT); last = (NEXT - 24) // 8
    struct.pack_into('<II', n, 32, 1, 200); struct.pack_into('<Q', n, 48, 0x2000); struct.pack_into('<Q', n, 32 + 8 + 8 + 100 * 8, 0x1000)
    struct.pack_into('<II', n, 32 + 1600, 0, last - 201)
    s = bytearray(304 * 1024); struct.pack_into('<QI', s, 16, 0x2000, 300000)
    b = bytes(p + n + s); h = Heap([(base, len(b))], C, {base: b})
    assert h.pages == {'fixed': 1, 'next fit': 1, 'one object': 1}, h.pages
    assert h.objects == {'Point': 3, 'kotlin.ByteArray': 2}, h.objects       # the third Point through its extra data
    assert h.bytes == {'Point': 96, 'kotlin.ByteArray': 1600 + 300024}, h.bytes
    assert Heap([(base, STEP)], C, {base: bytes(STEP)}).pages == {'(not read)': 1}
    print('ok')

if __name__ == '__main__':
    a = sys.argv[1:]
    if a[:1] == ['take'] and len(a) == 3: take(int(a[1]), a[2])
    elif a[:1] == ['show']: show(load(a[1]), int(a[2]) if len(a) > 2 else 40)
    elif a[:1] == ['diff']: diff(load(a[1]), load(a[2]), int(a[3]) if len(a) > 3 else 40)
    elif a == ['test']: test()
    else: sys.exit(__doc__)
