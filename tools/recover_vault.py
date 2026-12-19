#!/usr/bin/env python3
"""Recover a Vault folder on a computer, without the app.

A second safety net beside the app's own "Restore with recovery code". Copy the vault folder off the
tablet (USB, or any file manager), then run:

    pip install cryptography
    python3 recover_vault.py VAULT_FOLDER RECOVERY_CODE OUTPUT_FOLDER

Every file comes back with its real name and folders under OUTPUT_FOLDER. Nothing in VAULT_FOLDER
is changed. The format is described in app/src/main/java/com/tjshea/vault/core/Blob.kt.
Reads every format: 1.1.0's light files (footer at the end, only the first 1 MiB and last 256 KiB
scrambled), 1.0.4's (whole content scrambled) in the hidden .data folder, and 1.0.3's in the folder itself
(only the first 64 KB scrambled). A move into the vault that was cut off half-way is finished here too.
A file whose name was damaged comes back under "Recovered files" with its stored name. Files put in the
vault folder with a file manager and not hidden yet are plain already: they are copied under "Not yet hidden".
"""
import hashlib
import io
import hmac
import os
import struct
import sys

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
HEADER = 2048
SCRAMBLE = 64 * 1024
ITERATIONS = 12000
FOOTER = 2048
HEAD = 1024 * 1024
TAIL = 256 * 1024
PAD = 64 * 1024


def is_stored_name(n):
    return len(n) == 20 and all(c in "0123456789abcdef" for c in n)


def head_len(length):
    return min(length, HEAD)


def tail_len(length):
    return min(length - head_len(length), TAIL)


def peek_footer(f):
    """(state, salt, iv, L, B) of a v3 footer (the last FOOTER bytes), or None."""
    if len(f) < FOOTER or f[FOOTER - 8:] != b"TJVFOOT3":
        return None
    if f[0] != 0 or f[1] not in (0, 1) or f[2] != 3 or f[3] != 0:
        return None
    (length,) = struct.unpack(">q", f[36:44])
    h, t, b = struct.unpack(">iii", f[44:56])
    if length < 0 or h != head_len(length) or t != tail_len(length) or (b != 0 and b != h + t):
        return None
    return f[1], f[4:20], f[20:36], length, b


def parse_footer(f, enc):
    p = peek_footer(f)
    if p is None:
        return None
    (n,) = struct.unpack(">i", f[68:72])
    if n < 16 or 72 + n > FOOTER - 8:
        return None
    aad = bytearray(f[0:56])
    aad[1] = 0
    try:
        meta = AESGCM(enc).decrypt(f[56:68], f[72:72 + n], bytes(aad)).decode("utf-8")
    except Exception:
        return None
    parts = meta.split("\n")
    if len(parts) < 3 or parts[0] != "v3":
        return None
    return p, parts[1], int(parts[2] or 0)


def read_journal(path, enc):
    """(path, modified, length, iv or None) of a move note, or None."""
    try:
        b = open(path, "rb").read()
        parts = AESGCM(enc).decrypt(b[:12], b[12:], None).decode("utf-8").split("\n")
        if len(parts) >= 4 and parts[0] in ("j1", "j2"):
            iv = bytes.fromhex(parts[4]) if parts[0] == "j2" and len(parts) > 4 and len(parts[4]) == 32 else None
            return parts[1], int(parts[2]), int(parts[3]), iv
    except Exception:
        pass
    return None


def is_cut_backup(p, length, end, enc, iv):
    """True when the bytes of p from length to end are the start of the backup a move of length bytes writes."""
    h, t = head_len(length), tail_len(length)
    if end - length > h + t + FOOTER:
        return False
    pad = light_pad(enc, iv)
    with open(p, "rb") as f:
        hb = f.read(h)
        f.seek(length - t)
        tb = f.read(t)
        f.seek(length)
        got = f.read(min(end - length, h + t))
    want = unscramble_part(hb, 0, pad) + unscramble_part(tb, length - t, pad)
    # A byte still zero is backup that never reached the disk (a power cut can leave the file longer than what was
    # written into it); anything else that differs is the file's own.
    return all(g == w or g == 0 for g, w in zip(got, want))


def light_pad(enc, iv):
    return Cipher(algorithms.AES(enc), modes.CTR(iv)).encryptor().update(bytes(PAD))


def unscramble_part(data, start, pad):
    return bytes(b ^ pad[(start + i) % PAD] for i, b in enumerate(data))


def normalize(code):
    out = []
    for ch in code.upper():
        ch = {"O": "0", "I": "1", "L": "1"}.get(ch, ch)
        if ch in ALPHABET:
            out.append(ch)
        elif ch.isalnum():
            sys.exit("That recovery code has a character that is not used in codes: %r" % ch)
    if len(out) != 20:
        sys.exit("A recovery code has 20 letters and digits; got %d" % len(out))
    return "".join(out)


def derive(code, salt, iterations):
    master = hashlib.pbkdf2_hmac("sha256", code.encode(), salt, iterations, 32)
    enc = hmac.new(master, b"vault-enc", hashlib.sha256).digest()
    ver = hmac.new(master, b"vault-verify", hashlib.sha256).digest()
    return enc, ver


def parse_header(h, enc):
    if h[:8] != b"TJVBLOB1" or h[8] not in (0, 1) or h[9] not in (0, 1) or h[10] != 0 or h[11] != 0:
        return None
    is_dir = h[8] == 1
    full = h[9] == 1
    iv = h[28:44]
    nonce = h[44:56]
    (length,) = struct.unpack(">i", h[56:60])
    if length < 16 or 60 + length > HEADER:
        return None
    try:
        meta = AESGCM(enc).decrypt(nonce, h[60:60 + length], h[0:44]).decode("utf-8")
    except Exception:
        return None
    parts = meta.split("\n")
    if len(parts) < 3 or parts[0] != ("v2" if full else "v1"):
        return None
    return is_dir, full, iv, parts[1], int(parts[2] or 0)


BAD_CHARS = set('<>:"/\\|?*')
RESERVED = {"CON", "PRN", "AUX", "NUL"} | {"COM%d" % i for i in range(1, 10)} | {"LPT%d" % i for i in range(1, 10)}
MAX_NAME_BYTES = 200


def clean_part(part):
    """One folder or file name made safe for any computer (Windows, macOS, Linux; NTFS, FAT32, exFAT, ext4)."""
    s = "".join("_" if (c in BAD_CHARS or ord(c) < 32 or ord(c) == 127) else c for c in part)
    s = s.rstrip(" .")
    if s in ("", ".", ".."):
        s = "unnamed"
    if s.split(".")[0].upper() in RESERVED:
        s = "_" + s
    if len(s.encode("utf-8")) > MAX_NAME_BYTES:
        base, ext = os.path.splitext(s)
        if len(ext.encode("utf-8")) > 20:
            base, ext = s, ""
        room = MAX_NAME_BYTES - len(ext.encode("utf-8"))
        s = base.encode("utf-8")[:room].decode("utf-8", "ignore") + ext
    return s


def clean_rel(rel):
    return "/".join(clean_part(p) for p in rel.split("/") if p not in ("", ".", "..")) or "unnamed"


def safe_join(root, rel):
    target = os.path.normpath(os.path.join(root, *[p for p in rel.split("/") if p not in ("", ".", "..")]))
    if os.path.commonpath([os.path.abspath(target), os.path.abspath(root)]) != os.path.abspath(root):
        raise ValueError("bad path " + rel)
    return target


class HashingWriter:
    """Writes through to a file and hashes what passes, so a restored file is never read back into memory."""

    def __init__(self, f):
        self.f = f
        self.h = hashlib.sha256()

    def write(self, b):
        self.h.update(b)
        self.f.write(b)


def copy_range(src_path, start, length, out):
    with open(src_path, "rb") as f:
        f.seek(start)
        left = length
        while left > 0:
            chunk = f.read(min(1 << 20, left))
            if not chunk:
                raise IOError("%s is shorter than it should be" % src_path)
            out.write(chunk)
            left -= len(chunk)


def write_v3(p, enc, info, o):
    state, iv, length, backup = info
    pad = light_pad(enc, iv)
    h, t = head_len(length), tail_len(length)
    with open(p, "rb") as f:
        if state == 1:
            # A move cut off while its start and end were being scrambled: the backup holds them, scrambled.
            f.seek(length)
            hb = f.read(h)
            tb = f.read(t)
        else:
            hb = f.read(h)
            f.seek(length - t)
            tb = f.read(t)
    o.write(unscramble_part(hb, 0, pad))
    copy_range(p, h, length - h - t, o)
    o.write(unscramble_part(tb, length - t, pad))


def write_old(p, enc, full, iv, o):
    dec = Cipher(algorithms.AES(enc), modes.CTR(iv)).decryptor()
    with open(p, "rb") as f:
        f.seek(HEADER)
        pos = 0
        while True:
            chunk = f.read(1 << 20)
            if not chunk:
                break
            if full:
                o.write(dec.update(chunk))
            elif pos < SCRAMBLE:
                n = min(len(chunk), SCRAMBLE - pos)
                ks = dec.update(bytes(n))
                o.write(bytes(a ^ b for a, b in zip(chunk[:n], ks)) + chunk[n:])
            else:
                o.write(chunk)
            pos += len(chunk)


def free_target(out, path):
    target = safe_join(out, path)
    os.makedirs(os.path.dirname(target), exist_ok=True)
    base, ext = os.path.splitext(target)
    k = 2
    while os.path.exists(target):
        target = "%s (%d)%s" % (base, k, ext)
        k += 1
    return target


def tail_of(p):
    size = os.path.getsize(p)
    if size < FOOTER:
        return b""
    with open(p, "rb") as f:
        f.seek(size - FOOTER)
        return f.read(FOOTER)


def head_of(p):
    with open(p, "rb") as f:
        return f.read(HEADER)


def open_key(src, code, paths, moving):
    """(enc, salt, note): from the key file when it is whole and matches the code, else from the stored files."""
    keyfile = os.path.join(src, ".vk")
    note = None
    if os.path.isfile(keyfile):
        kb = open(keyfile, "rb").read()
        if len(kb) >= 60 and kb[:8] == b"TJVKEY01":
            (iterations,) = struct.unpack(">i", kb[8:12])
            if 1000 <= iterations <= 10000000:
                enc, ver = derive(code, kb[12:28], iterations)
                if hmac.compare_digest(ver, kb[28:60]):
                    return enc, kb[12:28], None
        note = "The key file (.vk) is damaged or does not match this code: the stored files were used instead."
    tried = 0
    for p in paths + moving:
        if tried >= 40:
            break
        ft = tail_of(p)
        pk = peek_footer(ft)
        if pk is not None:
            tried += 1
            enc, _ = derive(code, pk[1], ITERATIONS)
            if parse_footer(ft, enc) is not None:
                return enc, pk[1], note
            continue
        h = head_of(p)
        if len(h) == HEADER and h[:8] == b"TJVBLOB1":
            tried += 1
            enc, _ = derive(code, h[12:28], ITERATIONS)
            if parse_header(h, enc) is not None:
                return enc, h[12:28], note
    return None, None, note


def main():
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    src, code, out = sys.argv[1], normalize(sys.argv[2]), sys.argv[3]
    if not os.path.isdir(src):
        sys.exit("%s is not a folder" % src)
    rs, ro = os.path.realpath(src), os.path.realpath(out)
    try:
        inside = os.path.commonpath([rs, ro]) == rs
    except ValueError:  # another drive
        inside = False
    if inside:
        sys.exit("Choose an output folder outside the vault folder")
    # Stored files: the hidden data folder, then what 1.0.3 left in the folder itself (20-hex names).
    # Names starting with a dot are the key file, .nomedia, unfinished copies and move notes; ".m-" files
    # are moves cut off half-way, finished here.
    data = os.path.join(src, ".data")
    paths, moving = [], []
    for d, root in ((data, False), (src, True)):
        if not os.path.isdir(d):
            continue
        for n in sorted(os.listdir(d)):
            p = os.path.join(d, n)
            if not os.path.isfile(p):
                continue
            if n.startswith(".m-"):
                moving.append(p)
            elif n.startswith(".t-") and is_stored_name(n[3:]):
                paths.append(p)  # a checked copy cut off before its rename: read only if it is complete
            elif n.startswith(".") or (root and not is_stored_name(n)):
                continue
            else:
                paths.append(p)
    enc, salt, key_note = open_key(src, code, paths, moving)
    if enc is None:
        if not paths and not moving:
            sys.exit("No stored files found in %s. Did the copy include its hidden .data folder?" % src)
        sys.exit("That recovery code does not open the files in %s" % src)
    if key_note:
        print("Note: " + key_note)

    os.makedirs(out, exist_ok=True)
    # Each item: (stored file, format 3/2/1/0 for plain, path, modified, how to write it, length, is a temp)
    items = []
    unreadable = []
    unfinished = 0
    for p in paths:
        temp = os.path.basename(p).startswith(".t-")
        size = os.path.getsize(p)
        ft = tail_of(p) if size >= FOOTER else b""
        pk = peek_footer(ft)
        if pk is not None and (salt is None or pk[1] == salt) and size == pk[3] + pk[4] + FOOTER:
            if temp and pk[0] != 0:
                unfinished += 1
                continue
            parsed = parse_footer(ft, enc)
            path, modified = (parsed[1], parsed[2]) if parsed else ("Recovered files/" + os.path.basename(p), 0)
            items.append((p, 3, path, modified, (pk[0], pk[2], pk[3], pk[4]), pk[3], temp))
            continue
        if temp:
            unfinished += 1  # an unfinished copy (its original is still stored): never read as a file
            continue
        h = head_of(p) if size >= HEADER else b""
        info = parse_header(h, enc) if h else None
        if info is None:
            # Ours (same salt) but its name cannot be read: keep the content under "Recovered files".
            if len(h) == HEADER and h[:8] == b"TJVBLOB1" and h[8] == 0 and h[9] in (0, 1) and (salt is None or h[12:28] == salt):
                info = (False, h[9] == 1, h[28:44], "Recovered files/" + os.path.basename(p), 0)
            else:
                unreadable.append(os.path.relpath(p, src))
                continue
        is_dir, full, iv, path, modified = info
        if is_dir:
            try:
                os.makedirs(safe_join(out, clean_rel(path)), exist_ok=True)
            except Exception:
                pass
            continue
        items.append((p, 2 if full else 1, path, modified, (full, iv), size - HEADER, False))
    for p in moving:
        mid = os.path.basename(p)[3:]
        note = None
        for prefix in (".k-", ".j-"):  # the corrected note first
            for d in (data, src):
                j = os.path.join(d, prefix + mid)
                if note is None and os.path.isfile(j):
                    note = read_journal(j, enc)
        ft = tail_of(p)
        pk = peek_footer(ft)
        size = os.path.getsize(p)
        if pk is not None and (salt is None or pk[1] == salt) and size == pk[3] + pk[4] + FOOTER and (note is None or note[2] == pk[3]):
            parsed = parse_footer(ft, enc)
            path, modified = (parsed[1], parsed[2]) if parsed else (note[0], note[1]) if note else ("Recovered files/" + mid, 0)
            items.append((p, 3, path, modified, (pk[0], pk[2], pk[3], pk[4]), pk[3], False))
        else:
            # Nothing of it was changed yet: its first bytes are the plain file. Bytes after the noted length are
            # dropped only when they are the start of the backup the move was writing; otherwise they are the file's.
            path, modified, length, iv = note if note else ("Recovered files/" + mid, 0, size, None)
            if size > length and not (iv is not None and is_cut_backup(p, length, size, enc, iv)):
                length = size
            items.append((p, 0, path, modified, None, min(length, size), False))
    # A copy cut off while an older file was being re-stored can leave the same file twice. Such a twin (same name,
    # size and date, the same content) is restored once; files that only share a name are all restored.
    # Real stored files first, so a leftover copy never takes the clean name.
    items.sort(key=lambda it: (it[6], -it[1]))
    done = {}
    restored = 0
    renamed, failed = [], []
    for p, fmt, path, modified, how, length, temp in items:
        part = None
        try:
            rel = clean_rel(path)
            if rel != path:
                renamed.append((path, rel))
            target = free_target(out, rel)
            part = target + ".restoring"
            while os.path.exists(part):  # never write over anything already there
                part += "_"
            with open(part, "wb") as raw:
                w = HashingWriter(raw)
                if fmt == 3:
                    write_v3(p, enc, how, w)
                elif fmt == 0:
                    copy_range(p, 0, length, w)
                else:
                    write_old(p, enc, how[0], how[1], w)
            digest = w.h.digest()
            key = (path, length, modified)
            if key in done and done[key] == digest:
                os.remove(part)
                continue
            os.replace(part, target)
            part = None
            done.setdefault(key, digest)
            if modified > 0:
                try:
                    os.utime(target, (modified / 1000, modified / 1000))
                except (OSError, OverflowError, ValueError):
                    pass
            restored += 1
        except Exception as e:
            failed.append((path, "%s" % e))
            if part is not None and os.path.exists(part):
                try:
                    os.remove(part)
                except OSError:
                    pass
    # Files put in the vault folder with a file manager and not hidden yet: plain already, copied as they are.
    loose = 0
    for n in sorted(os.listdir(src)):
        p = os.path.join(src, n)
        if n.startswith(".") or (os.path.isfile(p) and is_stored_name(n)):
            continue
        files = []
        if os.path.isdir(p):
            for dp, dns, fns in os.walk(p):
                files += [os.path.join(dp, fn) for fn in fns]
        elif os.path.isfile(p):
            files.append(p)
        for fp in files:
            rel = os.path.relpath(fp, src).replace(os.sep, "/")
            try:
                t = free_target(out, clean_rel("Not yet hidden/" + rel))
                with open(t, "wb") as o:
                    copy_range(fp, 0, os.path.getsize(fp), o)
                loose += 1
            except Exception as e:
                failed.append(("Not yet hidden/" + rel, "%s" % e))
    print("Restored %d files to %s%s" % (restored, out,
          (", and copied %d files that were not hidden yet" % loose) if loose else ""))
    if renamed:
        print("%d names were changed to fit this computer, for example:" % len(renamed))
        for a, b in renamed[:10]:
            print("   %s  ->  %s" % (a, b))
    if unfinished:
        print("%d unfinished copies were left out (their originals are restored)." % unfinished)
    if unreadable or failed:
        if unreadable:
            print("WARNING: %d stored files could not be read (damaged, or the copy of the vault folder is incomplete):" % len(unreadable))
            for u in unreadable[:20]:
                print("   " + u)
            print("   Copy the vault folder from the tablet again, with its hidden .data folder, and run this again"
                  " before deleting anything on the tablet.")
        if failed:
            print("WARNING: %d files could not be written:" % len(failed))
            for a, b in failed[:20]:
                print("   %s: %s" % (a, b))
        sys.exit(2)
    if not items and not loose:
        print("WARNING: nothing was restored. Did the copy include the vault folder's hidden .data folder?")
        sys.exit(2)


if __name__ == "__main__":
    main()
