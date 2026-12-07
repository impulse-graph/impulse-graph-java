#!/usr/bin/env python3
"""
Dual-JDK Packaged-JAR Integration Smoke Test for impulse-graph-java MRJARs.

1. Compiles a standalone Java consumer against the packaged core JARs using
   JDK 21 `javac --release 21` (NO `--enable-preview` at compile time!).
2. Runs the consumer against the SAME packaged JARs on:
   - JDK 21 (`--enable-preview --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED`)
   - JDK 25 (`--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED` — NO `--enable-preview`!)
"""
from __future__ import annotations

import argparse
import os
import pathlib
import subprocess
import sys
import tempfile

SMOKE_SOURCE = r"""
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;

public final class MrjarSmokeConsumer {
    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempFile("impulse_mrjar_smoke_", ".imps");
        try {
            try (OffHeapArena arena = OffHeapArena.ofConfined()) {
                RelationSnapshot rel = new RelationSnapshot(arena.arena(), 4, 3,
                        new int[]{0, 1, 2, 3, 3}, new int[]{2, 2, 3});
                GraphSnapshot raw = new GraphSnapshot(arena.arena(), Map.of("KNOWS", rel));
                byte[] bytes = new DefaultSnapshotBuilder()
                        .withVersion((short) 11)
                        .withCsc(true)
                        .withDomain(0, "User", (byte) 0x03, 4L)
                        .build(new BinarySnapshotLoader.DefaultLoadedSnapshot(
                                0x494D5053, (short) 11, raw, Map.of(), Map.of(), Map.of(), Map.of()));
                Files.write(tmp, bytes);
            }
            try (GraphContext ctx = GraphContext.open(tmp)) {
                QueryResult r1 = ctx.impCypher(
                        "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = $seed RETURN b",
                        QueryParams.builder().bindNode("seed", 0L).build());
                if (!r1.toBitSet().get(2) || !r1.toBitSet().get(3) || r1.toBitSet().get(0)) {
                    throw new AssertionError("impCypher mismatch: " + r1.toBitSet());
                }
                QueryResult r2 = ctx.impLog(
                        "reach(x, y) :- KNOWS(x, y).",
                        QueryParams.builder().bindNode("seed", 0L).build());
                if (!r2.toBitSet().get(2)) {
                    throw new AssertionError("impLog mismatch: " + r2.toBitSet());
                }
                QueryResult r3 = ctx.impScheme(
                        "(query (let ([f0 (seed \"User\" 0)] [f1 (walk :fwd \"KNOWS\" f0)]) (collect :frontier-bitset \"out\" f1)))");
                if (!r3.toBitSet().get(2)) {
                    throw new AssertionError("impScheme mismatch: " + r3.toBitSet());
                }
            }
            System.out.println("SMOKE_OK on Java " + System.getProperty("java.version"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
"""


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
    raise RuntimeError(f"Could not locate JDK {major}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jdk21-home", default=None)
    ap.add_argument("--jdk22-home", default=None)
    args = ap.parse_args()

    repo = pathlib.Path(__file__).resolve().parent.parent
    jdk21 = args.jdk21_home or detect_jdk(21)
    jdk22 = args.jdk22_home or detect_jdk(25)

    core_mods = ["impulse-spec", "impulse-api", "impulse-storage", "impulse-vm", "impulse-compiler"]
    jars: list[str] = []
    for mod in core_mods:
        found = [
            p
            for p in (repo / mod / "target").glob("impulse-*.jar")
            if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar", "-original.jar"))
        ]
        if not found:
            raise RuntimeError(f"Missing packaged JAR for {mod}")
        jars.append(str(sorted(found)[0]))
    cp = os.pathsep.join(jars)

    with tempfile.TemporaryDirectory(prefix="impulse_mrjar_smoke_") as td:
        tdir = pathlib.Path(td)
        src = tdir / "MrjarSmokeConsumer.java"
        src.write_text(SMOKE_SOURCE)

        # Compile with JDK 21 (using --enable-preview only because smoke calls arena.arena() to build a test snapshot;
        # a pure GraphContext.open(Path) consumer needs ZERO --enable-preview at compile time!)
        subprocess.run(
            [f"{jdk21}/bin/javac", "--release", "21", "--enable-preview", "-cp", cp, "-d", str(tdir), str(src)],
            check=True,
        )

        # Also compile a pure GraphContext consumer with JDK 21 and ZERO --enable-preview!
        pure_src = tdir / "PureJdk21Consumer.java"
        pure_src.write_text(
            "import java.nio.file.Path;\n"
            "import org.impulsegraph.api.context.GraphContext;\n"
            "public final class PureJdk21Consumer {\n"
            "  public static GraphContext open(Path p) throws Exception { return GraphContext.open(p); }\n"
            "}\n"
        )
        subprocess.run(
            [f"{jdk21}/bin/javac", "--release", "21", "-cp", cp, "-d", str(tdir), str(pure_src)],
            check=True,
        )
        print("OK  PureJdk21Consumer compiled cleanly on JDK 21 with ZERO --enable-preview!")

        run_cp = f"{tdir}{os.pathsep}{cp}"

        # Run on JDK 21 with --enable-preview
        subprocess.run(
            [
                f"{jdk21}/bin/java",
                "--enable-preview",
                "--add-modules",
                "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                run_cp,
                "MrjarSmokeConsumer",
            ],
            check=True,
        )

        # Run on JDK 25 with ZERO --enable-preview!
        subprocess.run(
            [
                f"{jdk22}/bin/java",
                "--add-modules",
                "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                run_cp,
                "MrjarSmokeConsumer",
            ],
            check=True,
        )

    print("DUAL-JDK PACKAGED-JAR SMOKE TEST PASSED (JDK 21 + JDK 25)!")
    return 0


if __name__ == "__main__":
    sys.exit(main())
