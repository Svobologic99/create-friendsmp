"""Make the pack's mod versions match the server.

updater/server-mods.txt holds the file names of the jars in the server's mods folder (written by the
nightly server update). For every mod in the pack whose file is not on the server, look up its Modrinth
project and switch the .pw.toml to the version whose file name IS on the server. Client-only mods
(Sodium, Iris, ...) and mods that can't be matched are left alone.

Runs on GitHub Actions (needs api.modrinth.com). Usage: python3 updater/sync_from_server.py <pack root>
"""
import hashlib
import json
import pathlib
import re
import sys
import urllib.parse
import urllib.request

UA = "SvobologicStudios/friendsmp-updater (github.com/Svobologic99/create-friendsmp)"
root = pathlib.Path(sys.argv[1])
server_files = {l.strip() for l in (root / "updater/server-mods.txt").read_text().splitlines() if l.strip()}


def api(path):
    req = urllib.request.Request("https://api.modrinth.com/v2/" + path, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def field(text, key):
    m = re.search(rf'(?m)^{re.escape(key)} = "([^"]*)"', text)
    return m.group(1) if m else None


def q(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


changed = {}   # old rel -> (new rel, new text)
for meta in sorted((root / "mods").glob("*.pw.toml")):
    text = meta.read_text(encoding="utf-8")
    filename, project, side = field(text, "filename"), field(text, "mod-id"), field(text, "side") or "both"
    if not filename or not project or filename in server_files or side == "client":
        continue
    try:
        versions = api(f"project/{project}/version")
    except Exception as e:
        print(f"skip {filename}: {e}")
        continue
    match = None
    for v in versions:
        for f in v["files"]:
            if f["filename"] in server_files:
                match = (v, f)
                break
        if match:
            break
    if not match:
        print(f"not on server / no match: {filename}")
        continue
    v, f = match
    algo, digest = ("sha512", f["hashes"]["sha512"]) if "sha512" in f["hashes"] else ("sha1", f["hashes"]["sha1"])
    new = text
    new = re.sub(r'(?m)^filename = ".*"$', lambda m: f"filename = {q(f['filename'])}", new)
    new = re.sub(r'(?m)^url = ".*"$', lambda m: f"url = {q(f['url'])}", new)
    new = re.sub(r'(?m)^hash-format = ".*"$', lambda m: f'hash-format = "{algo}"', new, count=1)
    new = re.sub(r'(?m)^hash = ".*"$', lambda m: f'hash = "{digest}"', new, count=1)
    new = re.sub(r'(?m)^version = ".*"$', lambda m: f"version = {q(v['id'])}", new)
    stem = re.sub(r"\.jar$", "", f["filename"])
    new_rel = f"mods/{stem}.pw.toml"
    changed[f"mods/{meta.name}"] = (new_rel, new)
    print(f"{filename} -> {f['filename']}")

if not changed:
    print("pack already matches the server")
    sys.exit(0)

index_path = root / "index.toml"
index = index_path.read_text(encoding="utf-8")
for old_rel, (new_rel, new) in changed.items():
    (root / old_rel).unlink()
    (root / new_rel).write_bytes(new.encode("utf-8"))
    h = hashlib.sha256(new.encode("utf-8")).hexdigest()
    pattern = re.compile(r'(?m)^file = "' + re.escape(old_rel) + r'"\nhash = "[0-9a-f]+"')
    index, n = pattern.subn(lambda m: f'file = "{new_rel}"\nhash = "{h}"', index)
    if n != 1:
        sys.exit(f"index entry not found for {old_rel}")
index_path.write_bytes(index.encode("utf-8"))
index_hash = hashlib.sha256(index.encode("utf-8")).hexdigest()

pack_path = root / "pack.toml"
pack = pack_path.read_text(encoding="utf-8")
pack, n = re.subn(r'(\[index\][^\[]*?\nhash = ")[0-9a-f]+(")', lambda m: m.group(1) + index_hash + m.group(2), pack, flags=re.S)
if n != 1:
    sys.exit("could not find [index] hash in pack.toml")
pack_path.write_bytes(pack.encode("utf-8"))
