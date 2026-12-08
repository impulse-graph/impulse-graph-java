# Impulse Graph Engine — Java FFM Core (`impulse-graph-java`)

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

Pure Java off-heap graph snapshot engine and `ImpulseVM` bytecode interpreter for **Impulse Graph Engine**, targeting **Java 21 LTS** and **Java 22+ / Java 25 LTS** via Multi-Release JARs (`Multi-Release: true`).

---

## Architectural Properties

- **Off-Heap Snapshot Mapping (`OffHeapArena` / `OffHeapSlice`)**: Memory-maps immutable `.imps` v0.11.0 binary snapshot files via `OffHeapArena` and `OffHeapSlice`, isolating `java.lang.foreign` behind a version-independent facade.
- **Dual Runtime Target (JDK 21 LTS & JDK 22+/25 LTS MRJAR)**:
  - **Compile time**: User code compiles against `impulse-api` with standard JDK 21+ bytecode and **zero `--enable-preview` flags**.
  - **JDK 21 LTS runtime**: Requires `--enable-preview` (for JEP 442 FFM Preview 3 inside the FFM facade) and `--enable-native-access=ALL-UNNAMED`.
  - **JDK 22+ / JDK 25 LTS runtime**: Uses finalized FFM in `java.base` via `META-INF/versions/22/` with **zero `--enable-preview` flags**.
- **Optional SIMD Vector API**: `--add-modules jdk.incubator.vector` is **optional**. When present, `SimdBackendLoader` enables `VectorSimdBackend`; when omitted (or with `-Dimpulse.simd=false`), execution automatically falls back to `ScalarSimdBackend`.
- **Zero External Runtime Dependencies**: All core modules (`impulse-spec`, `impulse-api`, `impulse-storage`, `impulse-vm`, `impulse-compiler`, `impulse-builder`) have strictly **0 third-party runtime dependencies**.
- **Per-Domain Dense ID Independence ($0 \dots N_d-1$)**: Independent per-domain ID spaces with configurable physical integer widths (`uint16_t`, `uint32_t`, `uint64_t`) and explicit domain anchoring.
- **Kleisli Frontier Traversal Pipeline**: Frontier propagation $\langle D, S \rangle \xrightarrow{R} \langle D', S' \rangle$ with monoidic path reduction (`OR`, `MIN`, `MAX`, `SUM`).

---

## Modular Architecture

| Module | Scope & Role | Dependencies |
| :--- | :--- | :--- |
| **`impulse-spec`** | Binary snapshot layout constants (Page 0, 128-byte alignment, Section 2 string offsets). | **0** |
| **`impulse-api`** | Public contracts: `ImpulseGraphSnapshot`, `GraphContext`, `GraphSession`, `QueryParams`, `QueryResult`, `DomainView`, `Traversal`, `RowReader`, `OffHeapArena`, `OffHeapSlice`. | **0** |
| **`impulse-storage`** | Off-heap snapshot loader (`BinarySnapshotLoader`), `GraphSnapshot`, `RelationSnapshot`, CSR/CSC/COO accessors. | **0** |
| **`impulse-vm`** | Register VM (`R0`..`R15`, `F0`..`F15`, `V0`..`V15`), `GraphContextImpl` (lock-free proc cache, `Semaphore` workspace pool, blue/green `swap`), `VectorSimdBackend` / `ScalarSimdBackend`, `MethodHandle` JIT combinators. | **0** |
| **`impulse-compiler`** | ImpScheme v0.11 SSA IR, CEL optimizer, openCypher / ImpK / ImpLog compilers, `ImpulseQueryCompiler` SPI provider, `.impb` v11 bytecode emitter. | **0** |
| **`impulse-builder`** | Streaming snapshot builder (`SnapshotBuilder`), single-pass S3/disk serialization, topology sorting, and `OffHeapSlice` chunk iterators. | **0** |
| **`impulse-kotlin`** | Kotlin 2.1 DSL (`ImpulseContexts.withContext`, `impCypher`/`impK`/`impLog`/`impScheme`, `withSession`, `QueryParamsDsl`, Coroutines `Async` helpers). Depends only on `impulse-api`. | Kotlin stdlib + coroutines |
| **`impulse-scala`** | Scala 3 query DSL (`org.impulsegraph.scala.*`, `ImpulseQueryDsl`, `impulseQuery`), `RelationName` / `NodeId` opaque types, `ImpulseSnapshots` (`OffHeapArena`), and `Future` async helpers. | Scala 3 library |
| **`impulse-clojure`** | Clojure functional traversal wrappers (`org.impulsegraph.core`) and `with-snapshot` / `with-statement` macros. | Clojure |
| **`samples`** | Executable Java sample applications (excluded from publish/release). | **0** (Internal) |

---

## Quickstart

### 1. Maven Coordinates

```xml
<dependencies>
    <dependency>
        <groupId>org.impulsegraph</groupId>
        <artifactId>impulse-api</artifactId>
        <version>0.11.0</version>
    </dependency>
    <dependency>
        <groupId>org.impulsegraph</groupId>
        <artifactId>impulse-storage</artifactId>
        <version>0.11.0</version>
    </dependency>
    <dependency>
        <groupId>org.impulsegraph</groupId>
        <artifactId>impulse-vm</artifactId>
        <version>0.11.0</version>
    </dependency>
    <!-- Optional: Add impulse-compiler for openCypher, ImpK, ImpLog, and ImpScheme compilation -->
    <dependency>
        <groupId>org.impulsegraph</groupId>
        <artifactId>impulse-compiler</artifactId>
        <version>0.11.0</version>
    </dependency>
    <!-- Optional: Add impulse-builder for streaming snapshot generation -->
    <dependency>
        <groupId>org.impulsegraph</groupId>
        <artifactId>impulse-builder</artifactId>
        <version>0.11.0</version>
    </dependency>
</dependencies>
```

For JVM language bindings, see [impulse-kotlin](impulse-kotlin/README.md), [impulse-scala](impulse-scala/README.md), and [impulse-clojure](impulse-clojure/README.md).

### JVM Flags (MRJAR JDK 21 LTS & JDK 22+/25 LTS)

User projects require **no `--enable-preview` flags to compile** on JDK 21+.

| Java Runtime | Required Runtime Flags | Optional SIMD Acceleration Flag | Notes |
| :--- | :--- | :--- | :--- |
| **Java 22+ / Java 25 LTS** | `--enable-native-access=ALL-UNNAMED` | `--add-modules jdk.incubator.vector` | Finalized FFM in `java.base` via `META-INF/versions/22/`; zero preview flags. |
| **Java 21 LTS** | `--enable-preview --enable-native-access=ALL-UNNAMED` | `--add-modules jdk.incubator.vector` | Runtime `--enable-preview` enables JEP 442 FFM Preview 3. Zero preview flags needed to compile user code. |

> [!NOTE]
> `--add-modules jdk.incubator.vector` is **optional**. Omitting it (or setting `-Dimpulse.simd=false`) automatically activates `ScalarSimdBackend` with identical semantics.

### 2. Loading a Snapshot

```java
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import java.nio.file.Path;

try (OffHeapArena arena = OffHeapArena.ofShared()) {
    var loaded = BinarySnapshotLoader.loadSnapshot(Path.of("datasets/social.imps"), arena);
    ImpulseGraphSnapshot snap = loaded.getGraph();

    // Execute traversals against the immutable snapshot
}
```

### 3. Querying the Graph (Fluent Traversal API)

```java
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.traversal.DomainView;
import java.util.List;
import java.util.Set;

DomainView userDomain = snap.domain("User");

// 1. Domain Key <-> Internal ID Resolution
long denseId = userDomain.toDenseId("usr_alice"); // 0L (returns -1 if absent)
String key = userDomain.toKey(0); // "usr_alice"

// 2. Single-Node Query: find friends of "usr_alice"
List<String> friends = userDomain.fromKey("usr_alice").out("knows").toKeyList();

// 3. Union of Connections from Multiple Starting Nodes
Set<String> allFriends = userDomain.fromKeys("usr_alice", "usr_bob").out("knows").toKeySet();

// 4. Mutual (Shared) Friends via BitSet Intersection
ImpulseBitSet aliceFriends = userDomain.fromKey("usr_alice").out("knows").toBitSet();
ImpulseBitSet bobFriends   = userDomain.fromKey("usr_bob").out("knows").toBitSet();
aliceFriends.and(bobFriends); // in-place AND
List<String> mutual = userDomain.from(aliceFriends).toKeyList();

// 5. Edge Attribute Filtering (e.g. Time Windows)
Set<String> recent = userDomain.fromKey("usr_alice")
    .out("TRANSACTED", "edge.timestamp >= 1700000000 && edge.timestamp <= 1710000000")
    .toKeySet();
```

### 4. Auto-Cached Explicit-Language Queries (`GraphContext`)

`GraphContext` separates the logical query catalog (thread-safe and virtual-thread-safe, with a lock-free bounded proc cache, `Semaphore`-guarded workspace pool, and blue/green `swap(...)`) from the physical `.imps` file (`ImpulseGraphSnapshot`). Language selection is explicit:

```java
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.GraphSession;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import java.nio.file.Path;
import java.util.Map;

try (GraphContext ctx = GraphContext.open(Path.of("datasets/social.imps"))) {
    String reachCypher = "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = $seed RETURN b";

    // Pin critical query with matching parameter types so EAGER_STRICT swaps validate before cutover
    ctx.pin(QueryLanguage.IMP_CYPHER, reachCypher, Map.of("$seed", "NODE"));

    // 1. openCypher (hits pinned plan in proc cache)
    QueryResult reached = ctx.impCypher(
        reachCypher,
        QueryParams.builder().bindNode("seed", 0L).build()
    );
    System.out.println("Reached nodes: " + reached.count());

    // 2. ImpK DECIMAL(P, S) columnar reduction
    QueryResult total = ctx.impK("""
        bal : DECIMAL(10, 2) = load("User", "balance");
        total = sum(bal);
        """);
    System.out.println("Total balance: " + total.toDecimal64().toBigDecimal());

    // 3. Epoch-pinned multi-step frontier workflow (safe across concurrent blue/green swaps)
    try (GraphSession session = ctx.openSession()) {
        var hop1 = session.impCypher(
            reachCypher,
            QueryParams.builder().bindNode("seed", 0L).build()
        ).toFrontier();
        var hop2 = session.impCypher(
            reachCypher,
            QueryParams.builder().bindFrontier("seed", hop1).build()
        );
    }

    // 4. Blue/green atomic swap (EAGER_STRICT default recompiles pinned plans before cutover)
    ctx.swap(Path.of("datasets/social_v2.imps"));
}
```

> [!NOTE]
> `GraphContext` supports `impCypher(...)`, `impK(...)`, `impLog(...)`, and `impScheme(...)` via the `ServiceLoader`-discovered `ImpulseQueryCompiler` SPI (`impulse-compiler` on the runtime classpath). `ImpulseGraphSnapshot.prepare(String)` is deprecated as of `0.11.0`. See [docs/query-context.md](docs/query-context.md) and [docs/OPENCYPHER_REFERENCE.md](docs/OPENCYPHER_REFERENCE.md).

---

## Documentation

- [**Quickstart Guide**](docs/GETTING_STARTED.md) — Loading snapshots, basic traversals, filtering, variable node ID width configuration, and prepared statements.
- [**Advanced Querying Guide**](docs/ADVANCED_QUERYING.md) — Fixed-point loops (`repeatUntilStable`), monoidic reductions, state projections, and BitSet algebra.
- [**openCypher Dialect Reference**](docs/OPENCYPHER_REFERENCE.md) — Supported Cypher grammar (`MATCH`, `WHERE`, `RETURN`), edge attribute filtering, and frontier set semantics.
- [**Snapshot Builder Guide**](docs/SNAPSHOT_BUILDER.md) — Streaming snapshot construction, single-pass S3/disk serialization, and CSV/edge-list ingestion.
- [**Ingestion Strategies**](docs/ingestion-strategies.md) — Strategies for building `.imps` snapshots from large-scale tabular data and knowledge graphs.
- [**Memory & Performance Tuning Guide**](docs/MEMORY_TUNING_GUIDE.md) — `OffHeapArena` lifecycle management, primitive ID width selection, and optional Vector API JVM tuning flags.
- [**Compiler Architecture**](docs/COMPILER_ARCHITECTURE.md) — IR passes, optimization pipeline, `ImpAsm` disassembly inspection, and bytecode generation.
- [**Code Samples & Walkthroughs**](samples/src/main/java/org/impulsegraph/samples) — Standalone executable Java 21+ samples including traversals, CEL attribute filtering, pinned `GraphContext` queries, and snapshot creation.

---

## Code Samples

Check the [`samples/`](samples/src/main/java/org/impulsegraph/samples) directory for standalone, executable Java examples (each builds a self-contained v0.11 `.imps` fixture if no path argument is supplied):

1. **[`BasicTraversalSample.java`](samples/src/main/java/org/impulsegraph/samples/BasicTraversalSample.java)**: Snapshot loading via `OffHeapArena`, entity key resolution, single & multi-hop traversals, and bitset intersection.
2. **[`SimdFilteredQuerySample.java`](samples/src/main/java/org/impulsegraph/samples/SimdFilteredQuerySample.java)**: CEL predicate filtering on typed edge attributes with explicit key and schema guards.
3. **[`CompiledStatementSample.java`](samples/src/main/java/org/impulsegraph/samples/CompiledStatementSample.java)**: Pinned, auto-cached parameterized `GraphContext` openCypher queries with matching parameter type declarations.
4. **[`SnapshotBuilderSample.java`](samples/src/main/java/org/impulsegraph/samples/SnapshotBuilderSample.java)**: Streaming v0.11 `.imps` snapshot generation via `OffHeapSlice` chunks and verification via `BinarySnapshotLoader` and `GraphContext`.

---

## Build & Test Instructions

```bash
# Full clean reactor build and test run (JDK 22+ / Java 25 LTS auto-activated)
mvn clean test

# Run on Java 21 LTS (Preview FFM)
mvn clean test -Pjdk21

# Check or apply Spotless formatting (enforced in CI)
mvn spotless:check
mvn spotless:apply

# Run JaCoCo coverage or Pitest mutation coverage
mvn test -Pcoverage
mvn -Pmutation -pl impulse-compiler org.pitest:pitest-maven:mutationCoverage

# Run individual test suite within a specific module
mvn test -pl impulse-storage -Dtest=TestVectorSuiteTest

# Run individual test suite across the reactor without failing on uninvolved modules
mvn test -Dtest=TestVectorSuiteTest -Dsurefire.failIfNoSpecifiedTests=false
```

---

## License

Apache License 2.0. See [LICENSE](LICENSE) for details.
