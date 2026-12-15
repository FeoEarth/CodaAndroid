#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build, sign and publish only the four Coda iCloud binaries and their public metadata."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent.parent
PINS = ROOT / "app/src/main/assets/icloud"
REPO = "FeoEarth/CodaAndroid"
VERSION = "1.0.0"
# The published v1.0.0 manifest is immutable and its signature binds the old repository name.
MANIFEST_REPO = "FeoEarth/CodaAndroid_Release" if VERSION == "1.0.0" else REPO
TAG = f"icloud-drive-v{VERSION}"
ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62), "x86": (1, 3)}
PUBLIC = ["manifest.json", "manifest.sig", "signing.pem"]
BUNDLES = {abi: f"coda-icloud-{VERSION}-{abi}.so.gz" for abi in ABIS}
FILES = [*PUBLIC, *BUNDLES.values(), "NOTICE.txt"]


def check(ok, message):
    if not ok:
        raise SystemExit(message)


def read(*cmd):
    return subprocess.check_output(cmd)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def manifest(folder):
    items = []
    for abi, name in BUNDLES.items():
        packed = (folder / name).read_bytes()
        raw = read("gzip", "-dc", folder / name)
        check(len(raw) <= 12_000_000 and len(packed) <= 4_000_000, "Module exceeds hard limits")
        check(abi != "arm64-v8a" or len(packed) <= 3_000_000, "ARM64 exceeds 3 MB")
        check(raw[:4] == b"\x7fELF" and (raw[4], int.from_bytes(raw[18:20], "little")) == ABIS[abi],
              f"Wrong ABI for {name}")
        items.append(dict(abi=abi, file=name, size=len(raw), compressedSize=len(packed),
                          sha256=sha(raw), compressedSha256=sha(packed)))
    record = dict(schema=1, module="icloud-drive", version=VERSION, tag=TAG, repository=MANIFEST_REPO,
                  minApi=28, hostInterface=1, compression="gzip", assets=items)
    return (json.dumps(record, sort_keys=True, indent=2) + "\n").encode()


def checksum_list(folder):
    return "".join(f"{sha((folder / n).read_bytes())}  {n}\n" for n in FILES).encode()


def notices():
    base = PINS.parent / "licenses"
    return b"\n".join((base / name).read_bytes() for name in ["rclone-MIT.txt", "Go-BSD.txt"])


def verify(folder):
    for name in [*FILES, "SHA256SUMS"]:
        check((folder / name).is_file() and not (folder / name).is_symlink(), f"Missing or linked {name}")
    for name in PUBLIC:
        check((folder / name).read_bytes() == (PINS / name).read_bytes(), f"APK pin mismatch: {name}")
    subprocess.run(["openssl", "dgst", "-sha256", "-verify", PINS / "signing.pem",
                    "-signature", folder / "manifest.sig", folder / "manifest.json"], check=True)
    # Authenticate each compressed byte stream before allowing a decompressor to process it.
    signed = json.loads((folder / "manifest.json").read_bytes())
    check({a["file"] for a in signed["assets"]} == set(BUNDLES.values()), "Wrong release files")
    for item in signed["assets"]:
        archive = folder / item["file"]
        check(archive.stat().st_size == item["compressedSize"] and
              sha(archive.read_bytes()) == item["compressedSha256"], "Untrusted archive")
    check((folder / "manifest.json").read_bytes() == manifest(folder), "Incompatible payload")
    check((folder / "NOTICE.txt").read_bytes() == notices(), "License mismatch")
    check((folder / "SHA256SUMS").read_bytes() == checksum_list(folder), "Checksum mismatch")


def build(folder):
    key = Path(os.environ["CODA_ICLOUD_SIGNING_KEY"]).expanduser().resolve()
    check(key.is_file() and key.stat().st_mode & 0o077 == 0 and not any((path / ".git").exists() for path in key.parents)
          and folder not in key.parents and ROOT not in key.parents, "Supply a private signing key outside source and release directories (mode 0600)")
    check(read("openssl", "pkey", "-in", key, "-pubout") == (PINS / "signing.pem").read_bytes(),
          "Wrong module signing key")
    folder.mkdir(parents=True, exist_ok=True)
    check(not list(folder.iterdir()), "Choose an empty release directory")
    ndk = os.environ.get("ANDROID_NDK_HOME") or os.environ["ANDROID_HOME"] + "/ndk/27.2.12479018"
    elf = Path(ndk) / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["bash", ROOT / "icloud/build.sh", tmp], check=True)
        for abi, filename in BUNDLES.items():
            lib = Path(tmp) / abi / "libcodaicloud.so"
            symbols = read(elf, "-Ws", lib)
            segments = read(elf, "-Wl", lib).splitlines()
            check({line.split()[-1] for line in segments if line.strip().startswith(b"LOAD ")} == {b"0x4000"},
                  "Unaligned ELF segments")
            check(not any(x in read(elf, "-SW", lib) for x in [b".debug_", b".symtab"]), "Unstripped library")
            for method in (b"exchange", b"interfaceVersion"):
                check(b"Java_org_feoearth_coda_ICloudNative_" + method + b"\n" in symbols, "Missing JNI entry")
            (folder / filename).write_bytes(read("gzip", "-9nc", lib))
    (folder / "manifest.json").write_bytes(manifest(folder))
    subprocess.run(["openssl", "dgst", "-sha256", "-sign", key, "-out", folder / "manifest.sig",
                    folder / "manifest.json"], check=True)
    shutil.copyfile(PINS / "signing.pem", folder / "signing.pem")
    (folder / "NOTICE.txt").write_bytes(notices())
    (folder / "SHA256SUMS").write_bytes(checksum_list(folder))
    # Updating the app's pin requires an explicit application source change.
    for name in ["manifest.json", "manifest.sig"]:
        if (PINS / name).exists() and json.loads((PINS / "manifest.json").read_bytes())["tag"] == TAG:
            check((PINS / name).read_bytes() == (folder / name).read_bytes(), "Bump version before changing a pinned release")
    for name in ["manifest.json", "manifest.sig"]:
        shutil.copyfile(folder / name, PINS / name)
    verify(folder)


def publish(folder):
    verify(folder)
    # Exact allowlist, no globs. Never check out, commit or tag the source repository here.
    names = [*FILES, "SHA256SUMS"]
    gh = ["gh", "release"]
    remote = ["--repo", "github.com/" + REPO]
    notes = ("Coda Android · iCloud Drive " + VERSION + "\n\nAndroid 9+ (API 28), JNI v1, 16 KiB. "
             "Downloaded and verified by Coda. Unofficial Apple integration. "
             "The RSA/SHA-256 signature covers manifest.json, including both hashes for each ABI. "
             "See NOTICE.txt for rclone and Go licenses.")
    # Recover interrupted uploads without allowing a second artifact under the same tag.
    matching = []
    page = 1
    while True:
        releases = json.loads(read("gh", "api", "--hostname", "github.com",
                                   f"repos/{REPO}/releases?per_page=100&page={page}"))
        matching.extend(release for release in releases if release["tag_name"] == TAG)
        if len(releases) < 100:
            break
        page += 1
    check(len(matching) <= 1, "Ambiguous release tag")
    missing = set(names)
    if matching:
        release = matching[0]
        check(release["target_commitish"] == "main", "Unexpected release target")
        for asset in release["assets"]:
            name = asset["name"]
            check(name in missing and asset.get("state") == "uploaded" and
                  asset.get("digest") == "sha256:" + sha((folder / name).read_bytes()),
                  "Unexpected or changed asset. Inspect the release before continuing")
            missing.remove(name)
        if not release["draft"]:
            check(not missing, "Published release is missing files")
            print("Already published and verified", release["html_url"])
            return
    else:
        subprocess.run([*gh, "create", TAG, *remote, "--draft", "--latest=false", "--target", "main",
                        "--title", "iCloud Drive " + VERSION, "--notes", notes], check=True)
    if missing:
        subprocess.run([*gh, "upload", TAG, *remote, *(folder / n for n in sorted(missing))], check=True)
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run([*gh, "download", TAG, *remote, "--dir", tmp], check=True)
        check(set(os.listdir(tmp)) == set(names), "Unexpected draft assets")
        verify(Path(tmp))
    subprocess.run([*gh, "edit", TAG, *remote, "--draft=false", "--latest=false"], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["build", "verify", "publish"])
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    {"build": build, "verify": verify, "publish": publish}[args.action](args.folder.resolve())
