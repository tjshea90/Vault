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

Encrypted folders (1.3.0) need their own passwords besides the recovery code. For each one the password is asked for;
press Enter to leave a folder out. Without its password nobody can open it, this script included: it then says which
folders were not opened, restores everything else and ends with exit code 2. For many folders (or a test):
--passwords FILE, a text file with one password per line; each is tried on every encrypted folder. Delete that file
afterwards. What is on the disk: app/src/main/java/com/tjshea/vault/core/BoxFormat.kt.
"""
import getpass
import hashlib
import io
import hmac
import os
import struct
import sys
import unicodedata

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.kdf.scrypt import Scrypt

ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
HEADER = 2048
SCRAMBLE = 64 * 1024
ITERATIONS = 12000
FOOTER = 2048
HEAD = 1024 * 1024
TAIL = 256 * 1024
PAD = 64 * 1024


# Encrypted folders ("boxes")
BOX_FILE = b"TJVCRYP4"
BOX_RECORD = b"TJVCKEY4"
BLOCK = 4096
BOX_HEAD = 3 * BLOCK
STREAM = 40
SLOT = 1976
SEG = 64 * 1024
TAG = 16
FIRST = SEG - BOX_HEAD - TAG
NEXT = SEG - TAG
RETIRED = 3
LOST_BOX = "Recovered encrypted folder"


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


def hmac256(key, data):
    return hmac.new(key, data, hashlib.sha256).digest()


def hkdf(key, salt, info):
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=salt, info=info).derive(key)


class Record:
    """The key record of an encrypted folder: its key, locked with its password, and where the folder is."""

    def __init__(self, b, enc, salt):
        if len(b) != BLOCK or b[:8] != BOX_RECORD or b[8] != 1 or b[12:28] != salt:
            raise ValueError("not a key record of this vault")
        body = AESGCM(hmac256(enc, b"vault-box-record")).decrypt(b[28:40], b[40:], b[:28])
        self.id = body[:16]
        (self.generation,) = struct.unpack(">q", body[16:24])
        self.state, kind, n2, r, p = body[24:29]
        if kind != 1 or not 14 <= n2 <= 20 or r != 8 or not 1 <= p <= 16:
            raise ValueError("a key record this script does not know")
        self.n, self.r, self.p, self.kdf_salt = 1 << n2, r, p, body[29:61]
        self.nonce, self.wrapped = body[61:73], body[73:121]
        self.aad = b"vault-box-4 key" + self.id + bytes([kind, n2, r, p]) + self.kdf_salt
        (n,) = struct.unpack(">H", body[121:123])
        self.path = body[123:123 + n].decode("utf-8")

    def open(self, password):
        """The folder's key, or None when the password is not the right one."""
        pw = unicodedata.normalize("NFC", password).encode("utf-8")
        kek = Scrypt(salt=self.kdf_salt, length=32, n=self.n, r=self.r, p=self.p).derive(pw)
        try:
            return AESGCM(kek).decrypt(self.nonce, self.wrapped, self.aad)
        except Exception:
            return None


class Box:
    def __init__(self, records):
        top = max(r.generation for r in records)
        self.records = {r.wrapped: r for r in records if r.generation == top}.values()
        first = next(iter(self.records))
        self.id = first.id
        self.path = first.path if first.path and first.state != RETIRED else LOST_BOX
        self.files = []
        self.content = self.names = None

    def unlock(self, password):
        for r in self.records:
            key = r.open(password)
            if key is not None:
                self.content = hkdf(key, None, b"vault-box-4 content")
                self.names = hkdf(key, None, b"vault-box-4 names")
                return True
        return False


def box_route(h, block, enc, salt):
    """The id of the folder that a header block belongs to, or None."""
    b = h[block * BLOCK:(block + 1) * BLOCK]
    if len(b) != BLOCK or b[:8] != BOX_FILE or b[8] != 4 or b[12:28] != salt:
        return None
    try:
        return AESGCM(hmac256(enc, b"vault-box-route")).decrypt(b[28:40], b[40:72], b[:28] + b[-STREAM:])
    except Exception:
        return None


def box_id(h, enc, salt):
    return next((i for i in (box_route(h, n, enc, salt) for n in range(3)) if i is not None), None)


def box_header(h, box, enc, salt):
    """((is folder, modified, length, path) or None, stream header or None) from the three header blocks."""
    best, stream = None, None
    for n in (0, 1):
        b = h[n * BLOCK:(n + 1) * BLOCK]
        try:
            s = AESGCM(box.names).decrypt(b[72:84], b[84:72 + SLOT], b[:72] + bytes([n]) + b[-STREAM:])
        except Exception:
            continue
        seq, is_dir, modified, length, k = struct.unpack(">q?qqH", s[:27])
        if best is None or seq > best[0]:
            best, stream = (seq, is_dir, modified, length, s[27:27 + k].decode("utf-8")), b[-STREAM:]
    if stream is None:
        n = next((n for n in range(3) if box_route(h, n, enc, salt) == box.id), None)
        stream = None if n is None else h[(n + 1) * BLOCK - STREAM:(n + 1) * BLOCK]
    return (best[1:] if best else None), stream


def write_box_file(p, box, stream, o):
    """Decrypts the content of p into o; returns how many of its parts did not open (written as zeros)."""
    cipher = AESGCM(hkdf(box.content, stream[1:33], b"vault-box-4" + box.id))
    size = os.path.getsize(p)
    bad = seg = 0
    with open(p, "rb") as f:
        f.seek(BOX_HEAD)
        while True:
            chunk = f.read(SEG - BOX_HEAD if seg == 0 else SEG)
            last = f.tell() >= size
            if chunk or seg == 0:
                data, whole = bytes(max(0, len(chunk) - TAG)), False
                for flag in (last, not last):  # a file cut off between two parts ends with one that was not the last
                    try:
                        data = cipher.decrypt(stream[33:40] + struct.pack(">I?", seg, flag), chunk, None)
                        whole = flag == last
                        break
                    except Exception:
                        pass
                bad += not whole
                o.write(data)
            seg += 1
            if last:
                return bad


def ask_passwords(boxes, given):
    """Opens the encrypted folders: with the passwords in the file, else each is asked for."""
    for box in boxes:
        if given is not None:
            for pw in given:
                if box.unlock(pw):
                    break
            continue
        while box.content is None:
            try:
                pw = getpass.getpass('Password of the encrypted folder "%s" (Enter leaves it out): ' % box.path)
            except (EOFError, KeyboardInterrupt):
                print()
                break
            if not pw:
                break
            print("Checking...", end=" ", flush=True)
            print("open." if box.unlock(pw) else "that is not its password.")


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
    try:
        with open(p, "rb") as f:
            f.seek(size - FOOTER)
            return f.read(FOOTER)
    except OSError:
        return b""


def head_of(p, n=HEADER):
    """The first n bytes of p; zeros for a block that cannot be read (a bad sector), so that one bad file never stops the rest."""
    out = b""
    for at in range(0, n, BLOCK):
        want = min(BLOCK, n - at)
        try:
            with open(p, "rb", buffering=0) as f:
                f.seek(at)
                got = f.read(want)
        except OSError:
            got = bytes(want)
        out += got
        if len(got) < want:
            break
    return out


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
        elif h[:8] in (BOX_FILE, BOX_RECORD):
            tried += 1
            salt = h[12:28]
            enc, _ = derive(code, salt, ITERATIONS)
            h = head_of(p, BOX_HEAD)
            if h[:8] == BOX_FILE and box_id(h, enc, salt) is not None:
                return enc, salt, note
            try:
                Record(h, enc, salt)
                return enc, salt, note
            except Exception:
                pass
    return None, None, note


def main():
    args, given = sys.argv[1:], None
    if "--passwords" in args:
        i = args.index("--passwords")
        if i + 1 >= len(args):
            sys.exit(__doc__)
        with open(args[i + 1], encoding="utf-8") as f:
            given = [line.rstrip("\r\n") for line in f if line.strip()]
        del args[i:i + 2]
    if len(args) != 3:
        sys.exit(__doc__)
    src, code, out = args[0], normalize(args[1]), args[2]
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
    # Encrypted folders: their key records first, then which stored file belongs to which.
    records, boxed = {}, []
    for p in list(paths):
        h = head_of(p, BOX_HEAD)
        if h[:8] == BOX_RECORD:
            paths.remove(p)
            try:
                rec = Record(h, enc, salt)
            except Exception:
                if not os.path.basename(p).startswith(".t-"):
                    unreadable.append(os.path.relpath(p, src))
                continue
            # One under a temporary name counts only when there is no other.
            records.setdefault(rec.id, ([], []))[os.path.basename(p).startswith(".t-")].append(rec)
        elif peek_footer(tail_of(p)) is None:
            i = box_id(h, enc, salt)
            if i is not None:
                paths.remove(p)
                boxed.append((p, i))
            elif h[:8] == BOX_FILE and os.path.basename(p).startswith(".t-"):
                paths.remove(p)
                unfinished += 1
    boxes = {i: Box(real or temps) for i, (real, temps) in records.items()}
    keyless = [p for p, i in boxed if i not in boxes]
    for p, i in boxed:
        if i in boxes:
            boxes[i].files.append(p)
    boxes = sorted((b for b in boxes.values() if b.files or b.path != LOST_BOX), key=lambda b: b.path)
    ask_passwords(boxes, given)
    locked = [b for b in boxes if b.content is None]
    for b in boxes:
        if b.content is None:
            continue
        try:
            os.makedirs(safe_join(out, clean_rel(b.path)), exist_ok=True)
        except Exception:
            pass
        for p in b.files:
            temp = os.path.basename(p).startswith(".t-")
            name, stream = box_header(head_of(p, BOX_HEAD), b, enc, salt)
            if stream is None or (temp and name is None):
                if temp:
                    unfinished += 1
                else:
                    unreadable.append(os.path.relpath(p, src))
                continue
            is_dir, modified, length, rel = name or (False, 0, -1, "Recovered files/" + os.path.basename(p))
            if is_dir:
                try:
                    os.makedirs(safe_join(out, clean_rel(b.path + "/" + rel)), exist_ok=True)
                except Exception:
                    pass
                continue
            items.append((p, 4, b.path + "/" + rel, modified, (b, stream), length, temp))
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
    renamed, failed, broken = [], [], []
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
                bad = 0
                if fmt == 4:
                    bad = write_box_file(p, how[0], how[1], w)
                    if temp and bad:
                        raise ValueError("an unfinished copy")
                elif fmt == 3:
                    write_v3(p, enc, how, w)
                elif fmt == 0:
                    copy_range(p, 0, length, w)
                else:
                    write_old(p, enc, how[0], how[1], w)
            if fmt == 4 and length >= 0 and os.path.getsize(part) != length:
                bad += 1
            if bad:
                base, ext = os.path.splitext(rel)
                target = free_target(out, base + " (damaged)" + ext)
                broken.append(path)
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
    if locked:
        print("NOT OPENED, because their passwords were not given:")
        for b in locked:
            print('   the encrypted folder "%s": %d stored files, %.1f MB' % (b.path, len(b.files), sum(os.path.getsize(p) for p in b.files) / 1e6))
        print("   They are still in the vault folder. Run this again with the password; without it nobody can open them.")
    if keyless:
        print("WARNING: %d files belong to encrypted folders whose key records are missing. Without a record not even the" % len(keyless))
        print("   password opens them. Copy the vault folder again, or take the missing files from an older copy of it.")
    if broken:
        print("WARNING: %d files were damaged; what could be read of them was saved with (damaged) in the name:" % len(broken))
        for b in broken[:20]:
            print("   " + b)
    if locked or keyless or broken or unreadable or failed:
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
