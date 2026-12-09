#!/usr/bin/env python3
"""Builds the MWEB scanner library for Android (app/libs/mwebd.aar) with gomobile.

Runs on Windows and Linux. It needs:
  - Go of the version pinned below: --go, or GOROOT, or go on PATH
  - the Android SDK with the NDK pinned below: ANDROID_HOME
  - a JDK, for javac: JAVA_HOME

gomobile and gobind are installed at the pinned version into the work folder (--work, or SPARROW_GO_WORK),
which also holds the Go module and build caches, so nothing is written outside it and the output.

    python mwebd-go/build_aar.py --work D:/somewhere/go-work

Writes mwebd.aar and mwebd-sources.jar to --out (default app/libs) and prints the library's SHA-256.
"""
import argparse
import hashlib
import os
import shutil
import subprocess
import sys
from pathlib import Path

GO_VERSION = "go1.27.2"
X_MOBILE = "v0.0.0-20260611195102-4dd8f1dbf5d2"  # the golang.org/x/mobile line in go.mod
NDK_VERSION = "27.2.12479018"
ANDROID_API = "26"
TARGET = "android/arm64"
# Phones with 16 KB memory pages refuse a library laid out for 4 KB ("program alignment (4096) cannot be smaller than
# system page size (16384)"), and the private layer then shows as unavailable. 16 KB also loads on 4 KB phones.
PAGE_SIZE = 16384

HERE = Path(__file__).resolve().parent
EXE = ".exe" if sys.platform == "win32" else ""


def run(args, env, cwd=HERE):
    print("+", " ".join(str(a) for a in args), flush=True)
    result = subprocess.run([str(a) for a in args], env=env, cwd=str(cwd))
    if result.returncode != 0:
        sys.exit("failed with exit code %d: %s" % (result.returncode, args[0]))


def find_go(given):
    if given:
        return Path(given)
    if os.environ.get("GOROOT"):
        return Path(os.environ["GOROOT"]) / "bin" / ("go" + EXE)
    found = shutil.which("go")
    if not found:
        sys.exit("Go not found: pass --go, or set GOROOT, or put go on PATH")
    return Path(found)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--go", help="path to the go binary")
    parser.add_argument("--work", default=os.environ.get("SPARROW_GO_WORK"), help="folder for gomobile and the Go caches")
    parser.add_argument("--out", default=str(HERE.parent / "app" / "libs"), help="folder to write mwebd.aar to")
    parser.add_argument("--skip-tests", action="store_true", help="do not run the Go tests first")
    parser.add_argument("--page-size", type=int, default=PAGE_SIZE, help="largest memory page the library is laid out for")
    parser.add_argument("--target", default=TARGET, help="gomobile target; the app ships %s, add android/amd64 "
                        "for a build that also runs on an x86_64 emulator" % TARGET)
    args = parser.parse_args()

    if not args.work:
        sys.exit("say where gomobile and the Go caches go: --work or SPARROW_GO_WORK")
    go = find_go(args.go).resolve()
    work = Path(args.work).resolve()
    out = Path(args.out).resolve()
    android_home = os.environ.get("ANDROID_HOME")
    java_home = os.environ.get("JAVA_HOME")
    if not android_home or not java_home:
        sys.exit("ANDROID_HOME and JAVA_HOME must be set")
    ndk = Path(android_home) / "ndk" / NDK_VERSION
    if not (ndk / "source.properties").is_file():
        sys.exit("NDK %s not found under %s" % (NDK_VERSION, Path(android_home) / "ndk"))

    version = subprocess.run([str(go), "version"], capture_output=True, text=True).stdout.split()
    if len(version) < 3 or version[2] != GO_VERSION:
        sys.exit("this build is pinned to %s, found %s" % (GO_VERSION, " ".join(version)))

    tools = work / "bin"
    for folder in (tools, work / "gopath", work / "modcache", work / "cache", out):
        folder.mkdir(parents=True, exist_ok=True)

    env = dict(os.environ)
    env.update({
        "GOROOT": str(go.parent.parent),
        "GOPATH": str(work / "gopath"),
        "GOMODCACHE": str(work / "modcache"),
        "GOCACHE": str(work / "cache"),
        "GOBIN": str(tools),
        "GOTOOLCHAIN": "local",
        "ANDROID_HOME": android_home,
        "ANDROID_NDK_HOME": str(ndk),
        "PATH": os.pathsep.join([str(tools), str(go.parent), str(Path(java_home) / "bin"), os.environ.get("PATH", "")]),
    })
    env.pop("GOFLAGS", None)

    for tool in ("gomobile", "gobind"):
        run([go, "install", "golang.org/x/mobile/cmd/%s@%s" % (tool, X_MOBILE)], env)

    # gomobile writes the folder it builds from into the library, and -trimpath does not remove it. The module is
    # built from a copy under the work folder, so the library names that folder and not this checkout's path.
    src = work / "src" / "mwebd-go"
    if src.exists():
        shutil.rmtree(src)
    shutil.copytree(HERE, src, ignore=shutil.ignore_patterns("build_aar.py", "__pycache__"))

    # From here on the module files are taken as they are: a build that wants to change them stops
    env["GOFLAGS"] = "-mod=readonly"
    if not args.skip_tests:
        run([go, "test", "./..."], env, cwd=src)

    aar = out / "mwebd.aar"
    run([tools / ("gomobile" + EXE), "bind", "-target=" + args.target, "-androidapi", ANDROID_API, "-trimpath",
         "-ldflags=-s -w -extldflags=-Wl,-z,max-page-size=%d" % args.page_size, "-o", aar, "."], env, cwd=src)

    print("%s  %s" % (hashlib.sha256(aar.read_bytes()).hexdigest(), aar))


if __name__ == "__main__":
    main()
