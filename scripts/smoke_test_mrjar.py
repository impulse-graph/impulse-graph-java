#!/usr/bin/env python3
"""
Dual-JDK Packaged-JAR Integration Smoke Test for impulse-graph-java MRJARs.

Verifies against the exact packaged library JARs (`len(jars) == 1` per module):
  1. JDK 21 Zero-Preview Compile Guarantee:
     Compiles `PureJdk21Consumer` with JDK 21 `javac --release 21` (STRICTLY WITHOUT
     `--enable-preview`), calling `GraphContext`, `ImpulseGraphSnapshot`, `DomainView`,
     `QueryParams`, `ImpulseQueryBuilder`, and `SnapshotBuilder`, then executes it on
     both JDK 21 and JDK 25.
  2. Full OffHeap + Builder + Query Round-Trip:
     Exercises `OffHeapArena`, `OffHeapSlice`, `StreamingSnapshotWriter`, `GraphContext`
     (`impCypher`, `impLog`, `impScheme`), `DomainView`, `ImpulseQueryBuilder`, and
     `SimdBackendLoader`:
       - Compiled on JDK 25 with `javac --release 22` (ZERO `--enable-preview`) and run
         BOTH with `--add-modules jdk.incubator.vector` (asserting `VectorSimdBackend`)
         AND WITHOUT `--add-modules jdk.incubator.vector` (asserting `ScalarSimdBackend`
         fallback runs cleanly end-to-end with zero `NoClassDefFoundError`).
       - Compiled on JDK 21 with `javac --release 21 --enable-preview` (needed only when
         directly referencing the 2 JDK 21 preview facade classes `OffHeapArena` /
         `OffHeapSlice`) and run on JDK 21 both with and without `jdk.incubator.vector`.
  3. Secondary JAR Loadability (JDK 21 + JDK 25):
     Reflectively loads `StreamingSnapshotWriter` (`impulse-builder`),
     `org.impulsegraph.kotlin.ImpulseSnapshots` (`impulse-kotlin`),
     `org.impulsegraph.scala.ImpulseSnapshots` (`impulse-scala_3`), and resolves
     `org/impulsegraph/core.clj` (`impulse-clojure`).
"""
from __future__ import annotations

import argparse
import os
import pathlib
import subprocess
import sys
import tempfile

PURE_JDK21_CONSUMER_SOURCE = r"""
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.ImpulseQueryBuilder;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.builder.api.DomainDefinition;
import org.impulsegraph.builder.api.PrimitiveWidth;
import org.impulsegraph.builder.api.SnapshotBuilder;

public final class PureJdk21Consumer {
    public static void main(String[] args) throws Exception {
        Path snapshotPath = Path.of(args[0]);
        Path builderJar = Path.of(args[1]);
        Path kotlinJar = Path.of(args[2]);
        Path scalaJar = Path.of(args[3]);
        Path clojureJar = Path.of(args[4]);

        // 1. Pure 65.0 SnapshotBuilder API check (zero OffHeapSlice / java.lang.foreign references)
        byte[] emptyDomainBytes = SnapshotBuilder.create()
                .addDomain("Probe", DomainDefinition.builder(2L).idWidth(PrimitiveWidth.UINT32).build())
                .toByteArray();
        if (emptyDomainBytes.length < 4096) {
            throw new AssertionError("SnapshotBuilder produced unexpectedly small snapshot: " + emptyDomainBytes.length);
        }

        // 2. GraphContext explicit-language queries (impCypher, impLog, impScheme)
        try (GraphContext ctx = GraphContext.open(snapshotPath)) {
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

        // 3. ImpulseGraphSnapshot + DomainView + ImpulseQueryBuilder
        try (ImpulseGraphSnapshot snap = ImpulseGraphSnapshot.load(snapshotPath)) {
            DomainView users = snap.domain("User");
            ImpulseBitSet direct = users.from(0L).out("KNOWS").toBitSet();
            if (!direct.get(2) || direct.get(0)) {
                throw new AssertionError("DomainView traversal mismatch: " + direct);
            }
            ImpulseBitSet builderRes = new ImpulseQueryBuilder<ImpulseBitSet>()
                    .input("User", ArgType.SINGLE_NODE)
                    .walkEdge("KNOWS")
                    .collectBitSet()
                    .execute(snap, 0L);
            if (!builderRes.get(2) || builderRes.get(0)) {
                throw new AssertionError("ImpulseQueryBuilder mismatch: " + builderRes);
            }
        }

        // 4. Secondary JAR loadability checks (builder, kotlin, scala, clojure)
        verifySecondaryJars(builderJar, kotlinJar, scalaJar, clojureJar);

        System.out.println("PURE_JDK21_CONSUMER_OK on Java " + System.getProperty("java.version"));
    }

    private static void verifySecondaryJars(Path builderJar, Path kotlinJar, Path scalaJar, Path clojureJar)
            throws Exception {
        URL[] urls = new URL[] {
            builderJar.toUri().toURL(),
            kotlinJar.toUri().toURL(),
            scalaJar.toUri().toURL(),
            clojureJar.toUri().toURL(),
        };
        try (URLClassLoader cl = new URLClassLoader(urls, PureJdk21Consumer.class.getClassLoader())) {
            Class<?> writer = Class.forName("org.impulsegraph.builder.internal.StreamingSnapshotWriter", false, cl);
            Class<?> kotlinSnap = Class.forName("org.impulsegraph.kotlin.ImpulseSnapshots", false, cl);
            Class<?> scalaSnap = Class.forName("org.impulsegraph.scala.ImpulseSnapshots", false, cl);
            URL cljCore = cl.getResource("org/impulsegraph/core.clj");
            if (writer == null || kotlinSnap == null || scalaSnap == null || cljCore == null) {
                throw new AssertionError("Secondary JAR resource/class missing");
            }
        }
    }
}
"""

FULL_MRJAR_CONSUMER_SOURCE = r"""
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.ImpulseQueryBuilder;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.builder.api.CompressionScheme;
import org.impulsegraph.builder.api.DomainDefinition;
import org.impulsegraph.builder.api.PrimitiveWidth;
import org.impulsegraph.builder.api.RelationDefinition;
import org.impulsegraph.builder.api.Topology;
import org.impulsegraph.builder.internal.StreamingSnapshotWriter;
import org.impulsegraph.builder.spi.EdgeChunkIterator;
import org.impulsegraph.builder.spi.RelationDataSource;
import org.impulsegraph.vm.simd.SimdBackend;
import org.impulsegraph.vm.simd.SimdBackendLoader;

public final class FullMrjarConsumer {
    public static void main(String[] args) throws Exception {
        Path snapshotPath = Path.of(args[0]);
        String expectedSimdClass = args[1];
        boolean expectedVectorized = Boolean.parseBoolean(args[2]);
        Path builderJar = Path.of(args[3]);
        Path kotlinJar = Path.of(args[4]);
        Path scalaJar = Path.of(args[5]);
        Path clojureJar = Path.of(args[6]);

        // 1. Verify active SIMD backend (VectorSimdBackend vs ScalarSimdBackend fallback)
        SimdBackend simd = SimdBackendLoader.SIMD;
        if (!expectedSimdClass.equals(simd.getClass().getName()) || simd.isVectorized() != expectedVectorized) {
            throw new AssertionError(
                    "Unexpected SimdBackend: got " + simd.getClass().getName()
                            + " (vectorized=" + simd.isVectorized() + "), expected "
                            + expectedSimdClass + " (vectorized=" + expectedVectorized + ")");
        }
        double[] simdOut = new double[4];
        simd.f64ArithScalar(0, new double[] {1.0, 2.0, 3.0, 4.0}, 10.0, simdOut, 4);
        if (simdOut[0] != 11.0 || simdOut[3] != 14.0) {
            throw new AssertionError("SimdBackend f64ArithScalar mismatch");
        }

        // 2. Verify OffHeapArena + OffHeapSlice round-trip
        try (OffHeapArena arena = OffHeapArena.ofConfined()) {
            OffHeapSlice slice = arena.allocate(32L, 8L);
            slice.setIntLE(0L, 0x12345678);
            slice.setLongLE(8L, 0x0102030405060708L);
            if (slice.getIntLE(0L) != 0x12345678 || slice.getLongLE(8L) != 0x0102030405060708L) {
                throw new AssertionError("OffHeapSlice read/write mismatch");
            }
        }

        // 3. Build a real v0.11 .imps snapshot via impulse-builder StreamingSnapshotWriter
        List<int[]> edges = List.of(new int[] {0, 2}, new int[] {1, 2}, new int[] {2, 3});
        RelationDataSource dataSource = new RelationDataSource() {
            @Override
            public long getEdgeCount() {
                return edges.size();
            }

            @Override
            public EdgeChunkIterator getEdges() {
                return new EdgeChunkIterator() {
                    private int idx = 0;

                    @Override
                    public boolean hasNext() {
                        return idx < edges.size();
                    }

                    @Override
                    public int nextChunk(OffHeapSlice srcIds, OffHeapSlice tgtIds, int limit) {
                        int n = 0;
                        while (idx < edges.size() && n < limit) {
                            int[] e = edges.get(idx++);
                            srcIds.setIntAtIndexLE(n, e[0]);
                            tgtIds.setIntAtIndexLE(n, e[1]);
                            n++;
                        }
                        return n;
                    }
                };
            }
        };

        DomainDefinition userDomain = DomainDefinition.builder(4L)
                .idWidth(PrimitiveWidth.UINT32)
                .build();
        RelationDefinition knows = RelationDefinition.builder("User", "User")
                .addTopology(Topology.CSR, CompressionScheme.RAW)
                .addTopology(Topology.CSC, CompressionScheme.RAW)
                .dataSource(dataSource)
                .build();

        new StreamingSnapshotWriter()
                .withVersion((short) 11)
                .addDomain("User", userDomain)
                .addRelation("KNOWS", knows)
                .addFooterMetadata("smoke", "mrjar")
                .writeTo(snapshotPath);

        // 4. Query via GraphContext (impCypher, impLog, impScheme)
        try (GraphContext ctx = GraphContext.open(snapshotPath)) {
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

        // 5. Query via ImpulseGraphSnapshot + DomainView + ImpulseQueryBuilder
        try (ImpulseGraphSnapshot snap = ImpulseGraphSnapshot.load(snapshotPath)) {
            DomainView users = snap.domain("User");
            ImpulseBitSet direct = users.from(0L).out("KNOWS").toBitSet();
            if (!direct.get(2) || direct.get(0)) {
                throw new AssertionError("DomainView mismatch: " + direct);
            }
            ImpulseBitSet qRes = new ImpulseQueryBuilder<ImpulseBitSet>()
                    .input("User", ArgType.SINGLE_NODE)
                    .walkEdge("KNOWS")
                    .collectBitSet()
                    .execute(snap, 0L);
            if (!qRes.get(2) || qRes.get(0)) {
                throw new AssertionError("ImpulseQueryBuilder mismatch: " + qRes);
            }
        }

        // 6. Verify secondary JARs load cleanly on this JDK
        URL[] urls = new URL[] {
            builderJar.toUri().toURL(),
            kotlinJar.toUri().toURL(),
            scalaJar.toUri().toURL(),
            clojureJar.toUri().toURL(),
        };
        try (URLClassLoader cl = new URLClassLoader(urls, FullMrjarConsumer.class.getClassLoader())) {
            Class.forName("org.impulsegraph.builder.internal.StreamingSnapshotWriter", false, cl);
            Class.forName("org.impulsegraph.kotlin.ImpulseSnapshots", false, cl);
            Class.forName("org.impulsegraph.scala.ImpulseSnapshots", false, cl);
            if (cl.getResource("org/impulsegraph/core.clj") == null) {
                throw new AssertionError("Missing org/impulsegraph/core.clj in impulse-clojure JAR");
            }
        }

        System.out.println(
                "FULL_MRJAR_SMOKE_OK on Java " + System.getProperty("java.version")
                        + " [simd=" + simd.getClass().getSimpleName() + "]");
    }
}
"""

CORE_MODULES = [
    "impulse-spec",
    "impulse-api",
    "impulse-storage",
    "impulse-vm",
    "impulse-compiler",
    "impulse-builder",
]

SECONDARY_MODULES = [
    "impulse-kotlin",
    "impulse-scala",
    "impulse-clojure",
]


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


def resolve_single_jar(repo: pathlib.Path, mod: str) -> pathlib.Path:
    target = repo / mod / "target"
    found = sorted(
        p
        for p in target.glob("impulse-*.jar")
        if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar", "-original.jar"))
    )
    if len(found) != 1:
        raise RuntimeError(
            f"{mod}: expected exactly 1 packaged main JAR in {target}, "
            f"found {len(found)}: {[p.name for p in found]}"
        )
    return found[0]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jdk21-home", default=None)
    ap.add_argument("--jdk22-home", default=None)
    args = ap.parse_args()

    repo = pathlib.Path(__file__).resolve().parent.parent
    jdk21 = args.jdk21_home or detect_jdk(21)
    jdk22 = args.jdk22_home or detect_jdk(25)

    jar_map: dict[str, pathlib.Path] = {
        mod: resolve_single_jar(repo, mod) for mod in (*CORE_MODULES, *SECONDARY_MODULES)
    }
    core_cp = os.pathsep.join(str(jar_map[mod]) for mod in CORE_MODULES)
    secondary_args = [
        str(jar_map["impulse-builder"]),
        str(jar_map["impulse-kotlin"]),
        str(jar_map["impulse-scala"]),
        str(jar_map["impulse-clojure"]),
    ]

    with tempfile.TemporaryDirectory(prefix="impulse_mrjar_smoke_") as td:
        tdir = pathlib.Path(td)
        pure_src = tdir / "PureJdk21Consumer.java"
        full_src = tdir / "FullMrjarConsumer.java"
        pure_src.write_text(PURE_JDK21_CONSUMER_SOURCE)
        full_src.write_text(FULL_MRJAR_CONSUMER_SOURCE)

        pure_out_21 = tdir / "out_pure_21"
        full_out_21 = tdir / "out_full_21"
        full_out_25 = tdir / "out_full_25"
        for d in (pure_out_21, full_out_21, full_out_25):
            d.mkdir()

        fixture_21 = tdir / "fixture_21.imps"
        fixture_25_vec = tdir / "fixture_25_vec.imps"
        fixture_25_scalar = tdir / "fixture_25_scalar.imps"

        # 1. JDK 21 ZERO-preview compile guarantee (javac --release 21, NO --enable-preview!)
        subprocess.run(
            [
                f"{jdk21}/bin/javac",
                "--release",
                "21",
                "-cp",
                core_cp,
                "-d",
                str(pure_out_21),
                str(pure_src),
            ],
            check=True,
        )
        print("OK  PureJdk21Consumer compiled on JDK 21 with ZERO --enable-preview.")

        # 2. JDK 21 full consumer compile (references OffHeapArena/OffHeapSlice 65.65535 preview facades)
        subprocess.run(
            [
                f"{jdk21}/bin/javac",
                "--release",
                "21",
                "--enable-preview",
                "-cp",
                core_cp,
                "-d",
                str(full_out_21),
                str(full_src),
            ],
            check=True,
        )

        # 3. JDK 21 Run: FullMrjarConsumer WITH jdk.incubator.vector (assert VectorSimdBackend + build fixture)
        subprocess.run(
            [
                f"{jdk21}/bin/java",
                "--enable-preview",
                "--add-modules",
                "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                f"{full_out_21}{os.pathsep}{core_cp}",
                "FullMrjarConsumer",
                str(fixture_21),
                "org.impulsegraph.vm.simd.VectorSimdBackend",
                "true",
                *secondary_args,
            ],
            check=True,
        )

        # 4. JDK 21 Run: PureJdk21Consumer (zero-preview compiled!) against builder-generated fixture
        subprocess.run(
            [
                f"{jdk21}/bin/java",
                "--enable-preview",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                f"{pure_out_21}{os.pathsep}{core_cp}",
                "PureJdk21Consumer",
                str(fixture_21),
                *secondary_args,
            ],
            check=True,
        )

        # 5. JDK 21 Run: FullMrjarConsumer WITHOUT jdk.incubator.vector (assert ScalarSimdBackend fallback)
        subprocess.run(
            [
                f"{jdk21}/bin/java",
                "--enable-preview",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                f"{full_out_21}{os.pathsep}{core_cp}",
                "FullMrjarConsumer",
                str(fixture_21),
                "org.impulsegraph.vm.simd.ScalarSimdBackend",
                "false",
                *secondary_args,
            ],
            check=True,
        )

        # 6. JDK 25 ZERO-preview compile (javac --release 22, NO --enable-preview, including OffHeapArena/Slice!)
        subprocess.run(
            [
                f"{jdk22}/bin/javac",
                "--release",
                "22",
                "-cp",
                core_cp,
                "-d",
                str(full_out_25),
                str(full_src),
            ],
            check=True,
        )
        print("OK  FullMrjarConsumer compiled on JDK 25 (--release 22) with ZERO --enable-preview.")

        # 7. JDK 25 Run #1: WITH --add-modules jdk.incubator.vector (assert VectorSimdBackend, ZERO --enable-preview)
        subprocess.run(
            [
                f"{jdk22}/bin/java",
                "--add-modules",
                "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                f"{full_out_25}{os.pathsep}{core_cp}",
                "FullMrjarConsumer",
                str(fixture_25_vec),
                "org.impulsegraph.vm.simd.VectorSimdBackend",
                "true",
                *secondary_args,
            ],
            check=True,
        )

        # 8. JDK 25 Run #2: WITHOUT --add-modules jdk.incubator.vector (assert ScalarSimdBackend fallback)
        subprocess.run(
            [
                f"{jdk22}/bin/java",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                f"{full_out_25}{os.pathsep}{core_cp}",
                "FullMrjarConsumer",
                str(fixture_25_scalar),
                "org.impulsegraph.vm.simd.ScalarSimdBackend",
                "false",
                *secondary_args,
            ],
            check=True,
        )

        # 9. JDK 25 Run #3: Run JDK 21 zero-preview compiled bytecode on JDK 25 (ZERO --enable-preview)
        subprocess.run(
            [
                f"{jdk22}/bin/java",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                f"{pure_out_21}{os.pathsep}{core_cp}",
                "PureJdk21Consumer",
                str(fixture_25_scalar),
                *secondary_args,
            ],
            check=True,
        )

    print("DUAL-JDK PACKAGED-JAR SMOKE TEST PASSED (JDK 21 + JDK 25, Vector + Scalar Fallback, 9 JARs)!")
    return 0


if __name__ == "__main__":
    sys.exit(main())
