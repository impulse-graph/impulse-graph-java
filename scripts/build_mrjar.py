#!/usr/bin/env python3
"""
Two-pass JDK 21 + JDK 22+ Multi-Release JAR (MRJAR) builder for impulse-graph-java.

Pass 1 (JDK 21): `javac --release 21 --enable-preview` -> `target/classes/` (65.0 + 65.65535)
Pass 2 (JDK 22+): `javac --release 22` -> `target/classes-v22/` (66.0, zero preview)
Merge:
  - Copies into `target/classes/META-INF/versions/22/` ONLY `.class` files whose Pass-1
    header bytes 4..5 equal 0xFFFF (`minor_version == 65535`).
  - Re-packages each JAR via `mvn jar:jar` setting `-Dimpulse.multiRelease=true` ONLY on
    modules that contain `META-INF/versions/22/` entries.
"""
from __future__ import annotations

import argparse
import os
import pathlib
import shutil
import struct
import subprocess
import sys

MODULES = [
    "impulse-spec",
    "impulse-api",
    "impulse-storage",
    "impulse-vm",
    "impulse-compiler",
    "impulse-builder",
    "impulse-kotlin",
    "impulse-scala",
    "impulse-clojure",
    "samples",
]


def read_class_version(path: pathlib.Path) -> tuple[int, int]:
    with path.open("rb") as f:
        header = f.read(8)
    if len(header) < 8 or header[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError(f"Not a valid class file: {path}")
    minor, major = struct.unpack(">HH", header[4:8])
    return major, minor


def detect_jdk(major: int) -> str:
    env_key = f"JAVA{major}_HOME"
    if os.environ.get(env_key):
        return os.environ[env_key]
    if sys.platform == "darwin":
        for v in (str(major), f"{major}+") if major >= 22 else (str(major),):
            res = subprocess.run(
                ["/usr/libexec/java_home", "-v", v],
                capture_output=True,
                text=True,
            )
            if res.returncode == 0 and res.stdout.strip():
                return res.stdout.strip()
    raise RuntimeError(
        f"Could not locate JDK {major}. Set {env_key} or pass --jdk{major}-home."
    )


def run_mvn(repo: pathlib.Path, java_home: str, args: list[str]) -> None:
    env = os.environ.copy()
    env["JAVA_HOME"] = java_home
    env["PATH"] = f"{java_home}/bin:" + env.get("PATH", "")
    cmd = ["mvn", "-B", *args]
    print(f"[MRJAR] JAVA_HOME={java_home} {' '.join(cmd)}", flush=True)
    subprocess.run(cmd, cwd=repo, env=env, check=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jdk21-home", default=None)
    ap.add_argument("--jdk22-home", default=None)
    args = ap.parse_args()

    repo = pathlib.Path(__file__).resolve().parent.parent
    jdk21 = args.jdk21_home or detect_jdk(21)
    jdk22 = args.jdk22_home or detect_jdk(25)

    # Pass 1: JDK 21 (--release 21 --enable-preview)
    run_mvn(repo, jdk21, ["clean", "test-compile", "-Pjdk21", "-DskipTests"])

    # Snapshot Pass 1 classes and clear target/classes + maven-status so Pass 2 recompiles cleanly
    for mod in MODULES:
        cls_dir = repo / mod / "target" / "classes"
        v21_dir = repo / mod / "target" / "classes-v21"
        status_dir = repo / mod / "target" / "maven-status"
        if v21_dir.exists():
            shutil.rmtree(v21_dir)
        if cls_dir.exists():
            shutil.move(str(cls_dir), str(v21_dir))
        if status_dir.exists():
            shutil.rmtree(status_dir)

    # Pass 2: JDK 22+ (--release 22, zero preview)
    run_mvn(repo, jdk22, ["compile", "-Pjdk22-plus", "-DskipTests"])

    mrjar_modules: list[str] = []
    plain_modules: list[str] = []

    for mod in MODULES:
        cls_dir = repo / mod / "target" / "classes"
        v21_dir = repo / mod / "target" / "classes-v21"
        v22_dir = repo / mod / "target" / "classes-v22"
        if not v21_dir.exists():
            continue
        if v22_dir.exists():
            shutil.rmtree(v22_dir)
        if cls_dir.exists():
            shutil.move(str(cls_dir), str(v22_dir))
        shutil.move(str(v21_dir), str(cls_dir))

        copied = 0
        for p in sorted(cls_dir.rglob("*.class")):
            rel = p.relative_to(cls_dir)
            if rel.parts[0] == "META-INF":
                continue
            major, minor = read_class_version(p)
            if major > 65:
                raise RuntimeError(f"Pass 1 emitted classfile > 65 in {mod}: {rel} ({major}.{minor})")
            if minor == 65535:
                v22_src = v22_dir / rel
                if not v22_src.exists():
                    raise RuntimeError(f"Missing Pass-2 classfile for preview class {mod}:{rel}")
                v22_maj, v22_min = read_class_version(v22_src)
                if v22_maj != 66 or v22_min != 0:
                    raise RuntimeError(
                        f"Expected 66.0 for Pass-2 class {mod}:{rel}, got {v22_maj}.{v22_min}"
                    )
                dst = cls_dir / "META-INF" / "versions" / "22" / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(v22_src, dst)
                copied += 1

        if copied > 0:
            mrjar_modules.append(mod)
            print(f"[MRJAR] {mod}: {copied} preview classes mirrored to META-INF/versions/22/ (Multi-Release: true)")
        else:
            plain_modules.append(mod)
            print(f"[MRJAR] {mod}: 0 preview classes (pure 65.0 JAR)")

    # Package JARs with Multi-Release stamped ONLY on modules containing META-INF/versions/22/
    if mrjar_modules:
        run_mvn(
            repo,
            jdk22,
            ["jar:jar", "-pl", ",".join(mrjar_modules), "-Dimpulse.multiRelease=true"],
        )
    if plain_modules:
        run_mvn(
            repo,
            jdk22,
            ["jar:jar", "-pl", ",".join(plain_modules), "-Dimpulse.multiRelease=false"],
        )

    print("[MRJAR] Build complete.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
