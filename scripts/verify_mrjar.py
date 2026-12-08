#!/usr/bin/env python3
"""
Automated MRJAR & JPMS Bytecode Verification Gate for impulse-graph-java.

Supports full-repository verification (default) and single-module verification
(`--module <artifactId-or-dir>`) for Maven `verify` phase gating prior to `gpg:sign`.

Fails if:
  1. Target directory does not contain exactly 1 packaged main JAR (`len(jars) != 1`).
  2. Any root .class has major > 65 (breaks Java 21 LTS) or resides in the default package.
  3. Any root .class with minor == 65535 (Java 21 preview) lacks a matching 66.0
     entry under META-INF/versions/22/.
  4. Any META-INF/versions/22/**/*.class does not have version 66.0, or any other
     META-INF/versions/<N>/ directory exists.
  5. Exact 3-nest / 2-MRJAR invariant is violated:
       * impulse-api: OffHeapSlice, OffHeapArena
       * impulse-vm:  VectorSimdBackend
       * all other 7 library modules: 0 preview classes, 0 META-INF/versions/22/ entries
  6. Any orphan classfile exists in META-INF/versions/22/ (not matching a root class
     or an inner class of a mirrored nest whose outer class exists in root).
  7. Any mirrored nest in META-INF/versions/22/ is missing root nestmates (`Outer.class`
     or `Outer$*.class`).
  8. `Multi-Release` manifest header is not `"true"` on MRJARs or is present at all
     (including `"false"`) on non-MRJARs.
  9. `Automatic-Module-Name` is missing or invalid.
 10. Any JPMS split package exists across the 9 published library JARs (full-repo mode).
 11. `--require-release-jars` is enabled and `-sources.jar` or `-javadoc.jar` is missing,
     duplicated, or unreadable.
"""
from __future__ import annotations

import argparse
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

MODULE_TO_ARTIFACT: dict[str, str] = {
    "impulse-spec": "impulse-spec",
    "impulse-api": "impulse-api",
    "impulse-storage": "impulse-storage",
    "impulse-vm": "impulse-vm",
    "impulse-compiler": "impulse-compiler",
    "impulse-builder": "impulse-builder",
    "impulse-kotlin": "impulse-kotlin",
    "impulse-scala": "impulse-scala_3",
    "impulse-clojure": "impulse-clojure",
}

ARTIFACT_TO_MODULE: dict[str, str] = {v: k for k, v in MODULE_TO_ARTIFACT.items()}

EXPECTED_V22_NESTS: dict[str, set[str]] = {
    "impulse-api": {
        "org/impulsegraph/api/memory/OffHeapSlice",
        "org/impulsegraph/api/memory/OffHeapArena",
    },
    "impulse-vm": {
        "org/impulsegraph/vm/simd/VectorSimdBackend",
    },
}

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


def nest_root_of(rel_path: str) -> str:
    return rel_path[: -len(".class")].split("$", 1)[0]


def verify_module(
    repo: pathlib.Path,
    mod: str,
    require_release_jars: bool,
    pkg_to_jars: dict[str, set[str]],
    errors: list[str],
) -> tuple[int, bool]:
    target = repo / mod / "target"
    jars = sorted(
        p
        for p in target.glob("impulse-*.jar")
        if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar", "-original.jar"))
    )
    if len(jars) != 1:
        errors.append(
            f"{mod}: expected exactly 1 packaged main JAR in {target}, "
            f"found {len(jars)}: {[p.name for p in jars]}"
        )
        return 0, False

    jar_path = jars[0]
    expected_nests = EXPECTED_V22_NESTS.get(mod, set())

    if require_release_jars:
        stem = jar_path.name[: -len(".jar")]
        for suffix in ("-sources.jar", "-javadoc.jar"):
            found = sorted(target.glob(f"impulse-*{suffix}"))
            expected_file = target / f"{stem}{suffix}"
            if len(found) != 1 or found[0] != expected_file:
                errors.append(
                    f"{mod}: expected exactly 1 release artifact {expected_file.name} in {target}, "
                    f"found {[p.name for p in found]}"
                )
            else:
                try:
                    with zipfile.ZipFile(expected_file) as rzf:
                        if not rzf.namelist():
                            errors.append(f"{expected_file.name}: empty ZIP archive")
                except zipfile.BadZipFile as exc:
                    errors.append(f"{expected_file.name}: corrupt ZIP archive ({exc})")

    with zipfile.ZipFile(jar_path) as zf:
        names = set(zf.namelist())
        if "META-INF/MANIFEST.MF" not in names:
            errors.append(f"{jar_path.name}: missing META-INF/MANIFEST.MF")
            return 0, False
        mf = parse_manifest(zf.read("META-INF/MANIFEST.MF").decode("utf-8"))
        amn = mf.get("Automatic-Module-Name", "")
        if not VALID_MODULE_NAME.match(amn):
            errors.append(f"{jar_path.name}: invalid or missing Automatic-Module-Name: {amn!r}")

        mr_raw = mf.get("Multi-Release")
        if expected_nests:
            if mr_raw != "true":
                errors.append(
                    f"{jar_path.name}: MRJAR must stamp 'Multi-Release: true', got {mr_raw!r}"
                )
        else:
            if mr_raw is not None:
                errors.append(
                    f"{jar_path.name}: non-MRJAR must omit Multi-Release header (got {mr_raw!r})"
                )

        root_classes: set[str] = set()
        root_preview: set[str] = set()
        v22_classes: set[str] = set()
        root_by_nest: dict[str, set[str]] = collections.defaultdict(set)
        v22_by_nest: dict[str, set[str]] = collections.defaultdict(set)

        for name in sorted(names):
            if not name.endswith(".class"):
                continue
            if name.startswith("META-INF/versions/22/"):
                rel = name[len("META-INF/versions/22/") :]
                if "/" not in rel and rel != "module-info.class":
                    errors.append(f"{jar_path.name}: default-package v22 classfile {name}")
                v22_classes.add(rel)
                v22_by_nest[nest_root_of(rel)].add(rel)
                maj, mn = read_ver(zf.read(name))
                if maj != 66 or mn != 0:
                    errors.append(f"{jar_path.name}: {name} expected 66.0, got {maj}.{mn}")
            elif name.startswith("META-INF/versions/"):
                errors.append(f"{jar_path.name}: unexpected versioned classfile {name}")
            elif not name.startswith("META-INF/"):
                if "/" not in name and name != "module-info.class":
                    errors.append(f"{jar_path.name}: default-package root classfile {name}")
                root_classes.add(name)
                root_by_nest[nest_root_of(name)].add(name)
                maj, mn = read_ver(zf.read(name))
                if maj > 65:
                    errors.append(
                        f"{jar_path.name}: root class {name} has major {maj} > 65 (breaks JDK 21)"
                    )
                if mn == 65535:
                    root_preview.add(name)
                if "/" in name:
                    pkg = name.rsplit("/", 1)[0].replace("/", ".")
                    pkg_to_jars[pkg].add(mod)

        if not root_classes:
            errors.append(f"{jar_path.name}: contains 0 root .class files (missing staged classes?)")

        # Exact 3-nest / 2-JAR invariant
        actual_v22_nests = set(v22_by_nest.keys())
        if actual_v22_nests != expected_nests:
            errors.append(
                f"{jar_path.name}: expected META-INF/versions/22/ nests {sorted(expected_nests)}, "
                f"found {sorted(actual_v22_nests)}"
            )
        if not expected_nests and root_preview:
            errors.append(
                f"{jar_path.name}: non-MRJAR contains {len(root_preview)} root 65.65535 preview "
                f"class(es): {sorted(root_preview)[:5]}"
            )

        # Every root preview class must be present in v22
        missing_v22 = root_preview - v22_classes
        if missing_v22:
            errors.append(
                f"{jar_path.name}: {len(missing_v22)} root 65.65535 class(es) missing from "
                f"META-INF/versions/22/: {', '.join(sorted(missing_v22)[:5])}"
            )

        # Orphan-v22 check: every v22 entry must match a root class or be a Pass-2 inner class
        # of a mirrored nest whose outer class exists in root
        for rel in sorted(v22_classes):
            if rel not in root_classes:
                nest = nest_root_of(rel)
                outer_cls = f"{nest}.class"
                if "$" not in rel or outer_cls not in root_classes:
                    errors.append(
                        f"{jar_path.name}: orphan META-INF/versions/22/{rel} has no matching root "
                        f"class or root outer class {outer_cls}"
                    )

        # Nestmate-completeness check: every root member of a mirrored nest must be in v22
        for nest, v22_members in sorted(v22_by_nest.items()):
            root_members = root_by_nest.get(nest, set())
            missing_nestmates = root_members - v22_members
            if missing_nestmates:
                errors.append(
                    f"{jar_path.name}: incomplete nest in META-INF/versions/22/ for {nest}; "
                    f"missing root nestmate(s): {sorted(missing_nestmates)}"
                )

        mr_disp = mr_raw if mr_raw is not None else "absent"
        rel_disp = " +sources+javadoc" if require_release_jars else ""
        print(
            f"OK  {jar_path.name:<38} AMN={amn:<28} Multi-Release={mr_disp:<6} "
            f"v22_classes={len(v22_classes)}{rel_disp}"
        )
        return len(v22_classes), bool(v22_classes)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument(
        "--module",
        default=None,
        help="Verify a single module by directory name or Maven artifactId.",
    )
    ap.add_argument(
        "--packaging",
        default=None,
        help="Maven project packaging (skips cleanly when 'pom').",
    )
    ap.add_argument(
        "--require-release-jars",
        action="store_true",
        help="Require matching -sources.jar and -javadoc.jar artifacts.",
    )
    ap.add_argument(
        "--check-release-jars",
        default=None,
        help="Boolean string ('true'/'false') enabling release JAR checks from Maven.",
    )
    args = ap.parse_args()

    require_release_jars = args.require_release_jars or (
        args.check_release_jars is not None and args.check_release_jars.lower() == "true"
    )

    if args.packaging == "pom":
        print(f"SKIP {args.module or 'parent'} (packaging=pom)")
        return 0

    repo = pathlib.Path(__file__).resolve().parent.parent

    if args.module is not None:
        raw = args.module.strip()
        if raw in ("samples", "impulse-samples", "impulse-java-parent"):
            print(f"SKIP {raw} (non-library module)")
            return 0
        if raw in MODULE_TO_ARTIFACT:
            modules = [raw]
        elif raw in ARTIFACT_TO_MODULE:
            modules = [ARTIFACT_TO_MODULE[raw]]
        else:
            print(f"MRJAR VERIFICATION FAILED: unknown module '{raw}'", file=sys.stderr)
            return 1
    else:
        modules = list(LIBRARY_MODULES)

    errors: list[str] = []
    pkg_to_jars: dict[str, set[str]] = collections.defaultdict(set)
    total_v22 = 0
    mrjar_count = 0

    for mod in modules:
        v22_count, is_mrjar = verify_module(repo, mod, require_release_jars, pkg_to_jars, errors)
        total_v22 += v22_count
        if is_mrjar:
            mrjar_count += 1

    if args.module is None:
        if mrjar_count != len(EXPECTED_V22_NESTS):
            errors.append(
                f"Expected exactly {len(EXPECTED_V22_NESTS)} MRJARs ({sorted(EXPECTED_V22_NESTS.keys())}), "
                f"found {mrjar_count}"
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

    if args.module is not None:
        print(f"MRJAR MODULE VERIFICATION PASSED: {modules[0]} (v22_classes={total_v22}).")
    else:
        print(
            f"\nMRJAR VERIFICATION PASSED: {len(modules)} JARs ({mrjar_count} MRJARs, "
            f"{total_v22} v22 override classes, 0 split packages)."
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())
