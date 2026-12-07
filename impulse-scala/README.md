# `impulse-scala` — Scala 3 Extensions & DSL

Type-safe Scala 3 DSL for **Impulse Graph Engine** (`impulse-scala_3`, `0.11.0`), featuring `RelationName` / `NodeId` opaque types, receiver-less `using` query-builder forwarders (`ImpulseDsl`), `ImpulseSnapshots` / `ImpulseBitSet` extensions, and `Future`-based async execution.

## Maven Dependency

```xml
<dependency>
    <groupId>org.impulsegraph</groupId>
    <artifactId>impulse-scala_3</artifactId>
    <version>0.11.0</version>
</dependency>
```

## Example

```scala
import java.nio.file.Path
import org.impulsegraph.scala.*
import org.impulsegraph.scala.ImpulseSnapshots.withSnapshot

withSnapshot(Path.of("datasets/social.imps")) { snap =>
  val q = impulseQuery[java.lang.Long] {
    input("User", NodeId(0L))
    walkEdgeWithCel(RelationName("knows"), "edge.weight > 0.5")
  }.collectCount()

  val total: java.lang.Long = snap(q)
}
```
