#!/usr/bin/env python3
"""Recover a Vault folder on a computer, without the app.

A second safety net beside the app's own "Restore with recovery code". Copy the vault folder off the
tablet (USB, or any file manager), then run:

    pip install cryptography
    python3 recover_vault.py VAULT_FOLDER RECOVERY_CODE OUTPUT_FOLDER

Every file comes back with its real name and folders under OUTPUT_FOLDER. Nothing in VAULT_FOLDER
is changed. The format is described in app/src/main/java/com/tjshea/vault/core/Blob.kt.
Reads both layouts: files in the hidden .data folder (from 1.0.4, whole content scrambled) and files
1.0.3 kept in the folder itself (only the first 64 KB scrambled). A file whose name was damaged comes
back under "Recovered files" with its stored name.
"""
import hashlib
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


def safe_join(root, rel):
    target = os.path.normpath(os.path.join(root, *[p for p in rel.split("/") if p not in ("", ".", "..")]))
    if not target.startswith(os.path.normpath(root)):
        raise ValueError("bad path " + rel)
    return target


def main():
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    src, code, out = sys.argv[1], normalize(sys.argv[2]), sys.argv[3]
    # Stored files: the hidden data folder first, then what 1.0.3 left in the folder itself.
    # Names starting with a dot are the key file, .nomedia and unfinished copies: skipped.
    data = os.path.join(src, ".data")
    paths = []
    for d in (data, src):
        if os.path.isdir(d):
            paths += [os.path.join(d, n) for n in sorted(os.listdir(d)) if not n.startswith(".")]
    keyfile = os.path.join(src, ".vk")
    if os.path.isfile(keyfile):
        kb = open(keyfile, "rb").read()
        if kb[:8] != b"TJVKEY01":
            sys.exit("The .vk file is not a Vault key file")
        (iterations,) = struct.unpack(">i", kb[8:12])
        enc, ver = derive(code, kb[12:28], iterations)
        if not hmac.compare_digest(ver, kb[28:60]):
            sys.exit("That recovery code does not open this vault")
    else:
        enc = None
        for p in paths:
            if not os.path.isfile(p):
                continue
            with open(p, "rb") as f:
                h = f.read(HEADER)
            if len(h) == HEADER and h[:8] == b"TJVBLOB1":
                enc, _ = derive(code, h[12:28], ITERATIONS)
                if parse_header(h, enc) is None:
                    sys.exit("That recovery code does not open this vault")
                break
        if enc is None:
            sys.exit("No vault files found in " + src)

    os.makedirs(out, exist_ok=True)
    salt = kb[12:28] if os.path.isfile(keyfile) else None
    items = []
    skipped = 0
    for p in paths:
        if not os.path.isfile(p) or os.path.getsize(p) < HEADER:
            continue
        with open(p, "rb") as f:
            h = f.read(HEADER)
        info = parse_header(h, enc)
        if info is None:
            # Ours (same salt) but its name cannot be read: keep the content under "Recovered files".
            if h[:8] == b"TJVBLOB1" and h[8] == 0 and h[9] in (0, 1) and (salt is None or h[12:28] == salt):
                info = (False, h[9] == 1, h[28:44], "Recovered files/" + os.path.basename(p), 0)
            else:
                skipped += 1
                continue
        items.append((p, info))
    # A copy cut off while an older file was being re-scrambled can leave the same file twice:
    # keep the fully scrambled one.
    done = set()
    items.sort(key=lambda it: not it[1][1])
    restored = 0
    for p, (is_dir, full, iv, path, modified) in items:
        size = os.path.getsize(p) - HEADER
        if not is_dir and not full and (path, size, modified) in done:
            continue
        target = safe_join(out, path)
        if is_dir:
            os.makedirs(target, exist_ok=True)
            continue
        done.add((path, size, modified))
        os.makedirs(os.path.dirname(target), exist_ok=True)
        base, ext = os.path.splitext(target)
        k = 2
        while os.path.exists(target):
            target = "%s (%d)%s" % (base, k, ext)
            k += 1
        dec = Cipher(algorithms.AES(enc), modes.CTR(iv)).decryptor()
        with open(p, "rb") as f, open(target, "wb") as o:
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
        if modified > 0:
            os.utime(target, (modified / 1000, modified / 1000))
        restored += 1
    print("Restored %d files to %s%s" % (restored, out, (" (%d files were not this vault's)" % skipped) if skipped else ""))


if __name__ == "__main__":
    main()
