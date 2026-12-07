# `impulse-clojure` — Clojure / Scheme Lisp DSL

Functional Clojure wrappers for **Impulse Graph Engine** (`0.11.0`) in namespace `org.impulsegraph.core`, including `with-snapshot`, `with-statement`, domain-bound traversals, `ImpulseBitSet` sequence interop, and query execution.

## Maven Dependency

```xml
<dependency>
    <groupId>org.impulsegraph</groupId>
    <artifactId>impulse-clojure</artifactId>
    <version>0.11.0</version>
</dependency>
```

## Example

```clojure
(require '[org.impulsegraph.core :as ig])

(ig/with-snapshot [snap "datasets/social.imps"]
  (-> (ig/traverse snap :User 0)
      (ig/out :knows)
      (ig/to-vec)))
```
