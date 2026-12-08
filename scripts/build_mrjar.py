#!/usr/bin/env python3
"""
Two-pass JDK 21 + JDK 22+ Multi-Release JAR (MRJAR) builder for impulse-graph-java.

Pass 1 (JDK 21): `mvn clean compile -pl '!samples' -Pjdk21`
  -> `target/classes/` (65.0 + exact 3 preview class nests at 65.65535)
Pass 2 (JDK 22+): `mvn compile -pl '!samples' -Pjdk22-plus`
  -> `target/classes-v22/` (66.0, zero preview)
Merge & Stage:
  - Whenever ANY classfile in a top-level nest (`Outer.class` or `Outer$*.class`)
    has Pass-1 minor_version == 65535, mirrors the ENTIRE top-level nest from Pass 2
    into `target/classes/META-INF/versions/22/`, verifying every mirrored class is 66.0.
  - Enforces the exact 3-nest / 2-MRJAR invariant:
      * impulse-api: OffHeapSlice, OffHeapArena
      * impulse-vm:  VectorSimdBackend
      * all other 7 library modules: 0 preview classes, 0 META-INF/versions/22/ entries
  - Stages the merged class tree to `target/mrjar-classes/` for the `mrjar-staged`
    Maven profile and removes temporary `target/classes-v21/` and `target/classes-v22/`.
  - Packages all 9 library JARs via `mvn jar:jar` relying on `maven-jar-plugin:3.5.1`'s
    `detectMultiReleaseJar=true` (so non-MRJAR JARs omit `Multi-Release` completely).
"""
from __future__ import annotations

import argparse
import collections
import os
import pathlib
import shutil
import struct
import subprocess
import sys

LIBRARY_MODULES = [
    "impulse-spec",
    "impulse-api",
    "impulse-storage",
    "impulse-vm",
    "impulse-compiler",
    "impulse-builder",
    "impulse-kotlin",
    "impulse-scala",
    "impulse-clojure",
]

EXPECTED_PREVIEW_NESTS: dict[str, set[str]] = {
    "impulse-api": {
        "org/impulsegraph/api/memory/OffHeapSlice",
        "org/impulsegraph/api/memory/OffHeapArena",
    },
}

# Seam 2 (jdk.incubator.vector) is an incubator module on JDK 21 (65.0, not 65.65535),
# but is explicitly mirrored into META-INF/versions/22/ so JDK 22+/25 runs bytecode
# compiled against JDK 22+ Vector API and the 1-class impulse-vm MRJAR seam is exercised
# in CI ahead of future Vector API preview graduation.
EXPLICIT_SEAM_NESTS: dict[str, set[str]] = {
    "impulse-vm": {
        "org/impulsegraph/vm/simd/VectorSimdBackend",
    },
}

EXPECTED_V22_NESTS: dict[str, set[str]] = {
    mod: EXPECTED_PREVIEW_NESTS.get(mod, set()) | EXPLICIT_SEAM_NESTS.get(mod, set())
    for mod in (set(EXPECTED_PREVIEW_NESTS) | set(EXPLICIT_SEAM_NESTS))
}


def read_class_version(path: pathlib.Path) -> tuple[int, int]:
    with path.open("rb") as f:
        header = f.read(8)
    if len(header) < 8 or header[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError(f"Not a valid class file: {path}")
    minor, major = struct.unpack(">HH", header[4:8])
    return major, minor


def nest_root_of(rel_posix: str) -> str:
    if not rel_posix.endswith(".class"):
        raise ValueError(f"Expected .class path, got: {rel_posix}")
    return rel_posix[: -len(".class")].split("$", 1)[0]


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

    # Pass 1: JDK 21 (--release 21 --enable-preview), main sources only (exclude samples)
    run_mvn(repo, jdk21, ["clean", "compile", "-pl", "!samples", "-Pjdk21"])

    # Stash Pass 1 classes and clear target/maven-status so Pass 2 recompiles cleanly
    for mod in LIBRARY_MODULES:
        target = repo / mod / "target"
        cls_dir = target / "classes"
        v21_dir = target / "classes-v21"
        status_dir = target / "maven-status"
        stage_dir = target / "mrjar-classes"
        for d in (v21_dir, stage_dir):
            if d.exists():
                shutil.rmtree(d)
        if not cls_dir.exists():
            raise RuntimeError(f"Pass 1 did not produce {cls_dir}")
        shutil.move(str(cls_dir), str(v21_dir))
        if status_dir.exists():
            shutil.rmtree(status_dir)

    # Pass 2: JDK 22+ (--release 22, zero preview), main sources only (exclude samples)
    run_mvn(repo, jdk22, ["compile", "-pl", "!samples", "-Pjdk22-plus"])

    mrjar_modules: list[str] = []

    for mod in LIBRARY_MODULES:
        target = repo / mod / "target"
        cls_dir = target / "classes"
        v21_dir = target / "classes-v21"
        v22_dir = target / "classes-v22"
        stage_dir = target / "mrjar-classes"

        if not v21_dir.exists():
            raise RuntimeError(f"Missing Pass-1 stashed classes directory: {v21_dir}")
        if v22_dir.exists():
            shutil.rmtree(v22_dir)
        if cls_dir.exists():
            shutil.move(str(cls_dir), str(v22_dir))
        shutil.move(str(v21_dir), str(cls_dir))

        pass1_nests: dict[str, set[str]] = collections.defaultdict(set)
        preview_nests: set[str] = set()
        for p in sorted(cls_dir.rglob("*.class")):
            rel = p.relative_to(cls_dir)
            if rel.parts[0] == "META-INF":
                continue
            rel_posix = rel.as_posix()
            major, minor = read_class_version(p)
            if major > 65:
                raise RuntimeError(
                    f"Pass 1 emitted classfile > 65 in {mod}: {rel_posix} ({major}.{minor})"
                )
            nest = nest_root_of(rel_posix)
            pass1_nests[nest].add(rel_posix)
            if minor == 65535:
                preview_nests.add(nest)

        expected_preview = EXPECTED_PREVIEW_NESTS.get(mod, set())
        if preview_nests != expected_preview:
            raise RuntimeError(
                f"{mod}: preview nest mismatch — expected {sorted(expected_preview)}, "
                f"found {sorted(preview_nests)}"
            )

        mirror_nests = preview_nests | EXPLICIT_SEAM_NESTS.get(mod, set())
        expected_nests = EXPECTED_V22_NESTS.get(mod, set())
        if mirror_nests != expected_nests:
            raise RuntimeError(
                f"{mod}: v22 mirror nest mismatch — expected {sorted(expected_nests)}, "
                f"found {sorted(mirror_nests)}"
            )

        pass2_nests: dict[str, set[str]] = collections.defaultdict(set)
        if v22_dir.exists():
            for p in sorted(v22_dir.rglob("*.class")):
                rel = p.relative_to(v22_dir)
                if rel.parts[0] == "META-INF":
                    continue
                rel_posix = rel.as_posix()
                pass2_nests[nest_root_of(rel_posix)].add(rel_posix)

        # Whole-nest mirroring: mirror Outer.class + ALL Outer$*.class from Pass 2
        copied = 0
        for nest in sorted(mirror_nests):
            p1_members = pass1_nests[nest]
            p2_members = pass2_nests.get(nest, set())
            if not p2_members:
                raise RuntimeError(f"Missing Pass-2 classfiles for preview nest {mod}:{nest}")
            missing_in_p2 = p1_members - p2_members
            if missing_in_p2:
                raise RuntimeError(
                    f"Pass-1 nestmates missing from Pass 2 in {mod}:{nest}: {sorted(missing_in_p2)}"
                )
            for rel_posix in sorted(p2_members):
                v22_src = v22_dir / rel_posix
                v22_maj, v22_min = read_class_version(v22_src)
                if v22_maj != 66 or v22_min != 0:
                    raise RuntimeError(
                        f"Expected 66.0 for Pass-2 class {mod}:{rel_posix}, got {v22_maj}.{v22_min}"
                    )
                dst = cls_dir / "META-INF" / "versions" / "22" / rel_posix
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(v22_src, dst)
                copied += 1

        # Stage merged class tree for the Maven `mrjar-staged` profile and clean temp dirs
        if stage_dir.exists():
            shutil.rmtree(stage_dir)
        shutil.copytree(cls_dir, stage_dir)
        if v21_dir.exists():
            shutil.rmtree(v21_dir)
        if v22_dir.exists():
            shutil.rmtree(v22_dir)

        if copied > 0:
            mrjar_modules.append(mod)
            print(
                f"[MRJAR] {mod}: {len(preview_nests)} nest(s) / {copied} classfile(s) "
                f"mirrored to META-INF/versions/22/ (Multi-Release: true)"
            )
        else:
            print(f"[MRJAR] {mod}: 0 preview classes (pure Java 21 / 65.0 JAR)")

    if set(mrjar_modules) != set(EXPECTED_V22_NESTS.keys()):
        raise RuntimeError(
            f"Expected exact MRJAR modules {sorted(EXPECTED_V22_NESTS.keys())}, "
            f"got {sorted(mrjar_modules)}"
        )

    # Package all 9 library JARs using maven-jar-plugin's detectMultiReleaseJar=true
    run_mvn(
        repo,
        jdk22,
        ["jar:jar", "-pl", ",".join(LIBRARY_MODULES), "-Dmaven.jar.forceCreation=true"],
    )

    print(
        f"[MRJAR] Build complete: {len(LIBRARY_MODULES)} library JARs "
        f"({len(mrjar_modules)} MRJARs, {sum(len(v) for v in EXPECTED_V22_NESTS.values())} versioned nests)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
