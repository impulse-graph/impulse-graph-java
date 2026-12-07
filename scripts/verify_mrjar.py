#!/usr/bin/env python3
"""
Automated MRJAR & JPMS Bytecode Verification Gate for impulse-graph-java.

Fails if:
  1. Any root .class has major > 65 (breaks Java 21 LTS).
  2. Any root .class with minor == 65535 (Java 21 preview) lacks a matching 66.0
     entry under META-INF/versions/22/.
  3. Any META-INF/versions/22/**/*.class does not have version 66.0.
  4. Multi-Release: true in MANIFEST.MF does not match presence of META-INF/versions/22/.
  5. Automatic-Module-Name is missing or contains invalid characters (e.g. hyphens).
  6. Any JPMS split package exists across the published library JARs.
"""
from __future__ import annotations

import collections
import pathlib
import re
import struct
import sys
import zipfile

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

VALID_MODULE_NAME = re.compile(r"^[a-zA-Z_][a-zA-Z0-9_]*(\.[a-zA-Z_][a-zA-Z0-9_]*)*$")


def parse_manifest(text: str) -> dict[str, str]:
    entries: dict[str, str] = {}
    cur_key = None
    for line in text.splitlines():
        if line.startswith(" ") and cur_key:
            entries[cur_key] += line[1:]
        elif ":" in line:
            k, v = line.split(":", 1)
            cur_key = k.strip()
            entries[cur_key] = v.strip()
    return entries


def read_ver(data: bytes) -> tuple[int, int]:
    if len(data) < 8 or data[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("Invalid classfile magic")
    minor, major = struct.unpack(">HH", data[4:8])
    return major, minor


def main() -> int:
    repo = pathlib.Path(__file__).resolve().parent.parent
    errors: list[str] = []
    pkg_to_jars: dict[str, set[str]] = collections.defaultdict(set)
    total_v22 = 0

    for mod in LIBRARY_MODULES:
        target = repo / mod / "target"
        jars = [
            p
            for p in target.glob("impulse-*.jar")
            if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar", "-original.jar"))
        ]
        if not jars:
            errors.append(f"{mod}: no packaged JAR found in {target}")
            continue
        jar_path = sorted(jars)[0]
        with zipfile.ZipFile(jar_path) as zf:
            names = set(zf.namelist())
            if "META-INF/MANIFEST.MF" not in names:
                errors.append(f"{jar_path.name}: missing META-INF/MANIFEST.MF")
                continue
            mf = parse_manifest(zf.read("META-INF/MANIFEST.MF").decode("utf-8"))
            amn = mf.get("Automatic-Module-Name", "")
            if not VALID_MODULE_NAME.match(amn):
                errors.append(f"{jar_path.name}: invalid or missing Automatic-Module-Name: {amn!r}")

            root_preview: set[str] = set()
            v22_classes: set[str] = set()

            for name in sorted(names):
                if not name.endswith(".class"):
                    continue
                if name.startswith("META-INF/versions/22/"):
                    rel = name[len("META-INF/versions/22/") :]
                    v22_classes.add(rel)
                    maj, mn = read_ver(zf.read(name))
                    if maj != 66 or mn != 0:
                        errors.append(f"{jar_path.name}: {name} expected 66.0, got {maj}.{mn}")
                elif not name.startswith("META-INF/"):
                    maj, mn = read_ver(zf.read(name))
                    if maj > 65:
                        errors.append(f"{jar_path.name}: root class {name} has major {maj} > 65 (breaks JDK 21)")
                    if mn == 65535:
                        root_preview.add(name)
                    if "/" in name:
                        pkg = name.rsplit("/", 1)[0].replace("/", ".")
                        pkg_to_jars[pkg].add(mod)

            missing_v22 = root_preview - v22_classes
            if missing_v22:
                errors.append(
                    f"{jar_path.name}: {len(missing_v22)} root 65.65535 class(es) missing from META-INF/versions/22/: "
                    + ", ".join(sorted(missing_v22)[:5])
                )

            has_mr = mf.get("Multi-Release", "").lower() == "true"
            if v22_classes and not has_mr:
                errors.append(f"{jar_path.name}: has META-INF/versions/22/ entries but Multi-Release != true")
            if not v22_classes and has_mr:
                errors.append(f"{jar_path.name}: stamps Multi-Release: true but has NO META-INF/versions/22/ entries")

            total_v22 += len(v22_classes)
            print(
                f"OK  {jar_path.name:<38} AMN={amn:<28} Multi-Release={str(has_mr):<5} v22_classes={len(v22_classes)}"
            )

    splits = {p: sorted(ms) for p, ms in pkg_to_jars.items() if len(ms) > 1}
    if splits:
        for p, ms in sorted(splits.items()):
            errors.append(f"JPMS split package '{p}' across {ms}")

    if errors:
        print("\nMRJAR VERIFICATION FAILED:", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        return 1

    print(f"\nMRJAR VERIFICATION PASSED: {len(LIBRARY_MODULES)} JARs, {total_v22} v22 override classes, 0 split packages.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
