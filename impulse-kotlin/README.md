# `impulse-kotlin` — Kotlin Extensions & DSL

Idiomatic Kotlin 2.1 bindings for **Impulse Graph Engine** (`0.11.0`), depending **only on `impulse-api`** at compile time (`impulse-storage`, `impulse-vm`, and `impulse-compiler` are discovered at runtime via `ServiceLoader`).

Provides:
* **`ImpulseContexts` & `GraphContext` DSL**: explicit per-language auto-cached queries (`impCypher`, `impK`, `impLog`, `impScheme`), `QueryParamsDsl` (scalars, frontiers, and typed vectors), epoch-pinned `withSession { ... }`, caller-owned `withWorkspace { ... }`, and Coroutines `Async` wrappers (`impCypherAsync`, `impKAsync`, `impLogAsync`, `impSchemeAsync`).
* **Physical snapshot inspection**: `ImpulseSnapshots.withSnapshot` / `ImpulseSnapshots.load(path, OffHeapArena)`, `snapshotHeader`, `domainMetas`, `relations`, `indexMetas`, `metadata`, `toDecimal64(...)`, and `ImpulseGraphQuery.toImpScheme()`.
* **Fluent traversal & BitSet extensions**: `@JvmInline value class NodeId`, `RelationName`, `DomainView`, `ImpulseBitSet.asSequence()` / `toList()` / `toSet()` / `in`.

## Maven Dependencies

```xml
<dependency>
    <groupId>org.impulsegraph</groupId>
    <artifactId>impulse-kotlin</artifactId>
    <version>0.11.0</version>
</dependency>
<!-- Runtime SPI providers -->
<dependency>
    <groupId>org.impulsegraph</groupId>
    <artifactId>impulse-vm</artifactId>
    <version>0.11.0</version>
    <scope>runtime</scope>
</dependency>
<dependency>
    <groupId>org.impulsegraph</groupId>
    <artifactId>impulse-compiler</artifactId>
    <version>0.11.0</version>
    <scope>runtime</scope>
</dependency>
```

## Example: `GraphContext` (`impCypher`, `impK`, `impScheme`, Sessions & Swap)

```kotlin
import org.impulsegraph.api.context.GraphContextConfig
import org.impulsegraph.kotlin.*
import java.nio.file.Path

val cfg = GraphContextConfig.builder()
    .maxWorkspaces(16)
    .defaultGasLimit(100_000L)
    .build()

ImpulseContexts.withContext(Path.of("datasets/social.imps"), cfg) { ctx ->
    val reachCypher = "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = \$seed RETURN b"

    // Pin critical production query with explicit parameter types matching bindNode("seed", ...)
    ctx.pinImpCypher(reachCypher, mapOf("\$seed" to "NODE"))

    // 1. Explicit openCypher execution (hits pinned plan in lock-free proc cache)
    val reached: Set<Int> = ctx.impCypher(reachCypher) {
        bindNode("seed", 0L)
    }.toBitSet().toSet()

    // 2. Explicit ImpK DECIMAL(P, S) reduction
    val totalBalance = ctx.impK("""
        bal : DECIMAL(10, 2) = load("User", "balance");
        total = sum(bal);
    """.trimIndent()).toDecimal64()

    // 3. Explicit ImpScheme with typed Decimal64 parameter
    val count = ctx.impScheme("""
        (query
          (param ${'$'}min (decimal 10 2))
          (let ([f0 (domain-all "User")]
                [f1 (node-filter f0 (lambda (u) (>= (attr u "balance") ${'$'}min)))])
            (collect :frontier-bitset "users" f1)))
    """.trimIndent()) {
        bindDecimal64("min", "100.00".toDecimal64(10, 2))
    }.count()

    // 4. Epoch-pinned multi-step frontier workflow + optional caller-owned workspace
    ctx.withSession { session ->
        ctx.withWorkspace { ws ->
            val hop1 = session.impCypher(reachCypher, workspace = ws) {
                bindNode("seed", 0L)
            }.toFrontier()
            val hop2 = session.impCypher(reachCypher, workspace = ws) {
                bindFrontier("seed", hop1)
            }.toBitSet().toSet()
        }
    }

    // 5. Blue/green atomic swap (recompiles pinned plans before cutover, drains old epoch)
    ctx.swap(Path.of("datasets/social_v2.imps"))
}
```
