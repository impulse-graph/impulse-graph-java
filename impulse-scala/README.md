# `impulse-scala` — Scala 3 Extensions & DSL

Type-safe Scala 3 bindings for **Impulse Graph Engine** (`impulse-scala_3`, `0.11.0`), depending only on `impulse-api` at compile time (`impulse-storage`, `impulse-vm`, and `impulse-compiler` are discovered at runtime via `ServiceLoader`).

Provides:
* **Scala 3 query DSL (`org.impulsegraph.scala.*`)**: `ImpulseQueryDsl`, `impulseQuery { ... }` receiver-less `using` context functions, `ExtendedOpsDsl`, and `RelationName` / `NodeId` opaque types (`DomainTypes`).
* **Off-heap snapshot lifecycle & inspection**: `ImpulseSnapshots.withSnapshot` and `ImpulseSnapshots.load(path, OffHeapArena)`, metadata/domain/relation extensions, and `ImpulseGraphQuery.toImpScheme()`.
* **BitSet, Decimal64 & async helpers**: `ImpulseBitSet` (`toScalaSeq`, `toScalaSet`, `containsNode`), `Decimal64` extensions, and `Future`-based `executeAsync`.

## Maven Dependencies

```xml
<dependency>
    <groupId>org.impulsegraph</groupId>
    <artifactId>impulse-scala_3</artifactId>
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

## Example

```scala
import java.nio.file.Path
import org.impulsegraph.api.memory.OffHeapArena
import org.impulsegraph.scala.*
import org.impulsegraph.scala.ImpulseSnapshots.{load, withSnapshot}

val query = impulseQuery[java.lang.Long] {
  input("User", NodeId(0L))
  walkEdgeWithCel(RelationName("knows"), "edge.weight > 0.5")
}.collectCount()

// Inspect generated ImpScheme IR
val ir: String = query.toImpScheme()

// Scoped OffHeapArena lifecycle via withSnapshot
withSnapshot(Path.of("datasets/social.imps")) { snap =>
  val total: java.lang.Long = snap(query)
}

// Or explicit OffHeapArena lifecycle
val arena = OffHeapArena.ofShared()
try
  val snap = load(Path.of("datasets/social.imps"), arena)
  try
    val total: java.lang.Long = snap(query)
  finally snap.close()
finally arena.close()
```
