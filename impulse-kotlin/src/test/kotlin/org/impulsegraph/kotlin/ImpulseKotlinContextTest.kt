package org.impulsegraph.kotlin

import kotlinx.coroutines.test.runTest
import org.impulsegraph.api.context.GraphContextConfig
import org.impulsegraph.api.context.StaleEpochException
import org.impulsegraph.api.memory.OffHeapArena
import org.impulsegraph.storage.csr.BinarySnapshotLoader
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder
import org.impulsegraph.storage.csr.GraphSnapshot
import org.impulsegraph.storage.csr.RelationSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class ImpulseKotlinContextTest {
    companion object {
        private const val TYPE_DECIMAL64: Byte = 0x15
    }

    private fun writeSnapshot(
        file: Path,
        offsets: IntArray,
        targets: IntArray,
        balances: LongArray,
    ): Path {
        val n = offsets.size - 1
        val balBuf = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN)
        balances.forEach { balBuf.putLong(it) }
        OffHeapArena.ofConfined().use { arena ->
            val rel = RelationSnapshot(arena, n, targets.size, offsets, targets)
            val raw = GraphSnapshot(arena, mapOf("KNOWS" to rel))
            val bytes =
                DefaultSnapshotBuilder()
                    .withVersion(11.toShort())
                    .withDomain(0, "User", 0x03.toByte(), n.toLong())
                    .withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2, balBuf.array(), null, null)
                    .build(
                        BinarySnapshotLoader.DefaultLoadedSnapshot(
                            0x494D5053,
                            11.toShort(),
                            raw,
                            emptyMap(),
                            emptyMap(),
                            emptyMap(),
                            emptyMap(),
                        ),
                    )
            Files.write(file, bytes)
        }
        return file
    }

    @Test
    fun testKotlinGraphContextImpCypherImpKSessionAndSwap() =
        runTest {
            val v1 = Files.createTempFile("kotlin-ctx-v1", ".imps")
            val v2 = Files.createTempFile("kotlin-ctx-v2", ".imps")
            try {
                writeSnapshot(v1, intArrayOf(0, 1, 2, 3, 3), intArrayOf(2, 2, 3), longArrayOf(10_000L, 25_050L, 7_525L, 1_000L))
                writeSnapshot(v2, intArrayOf(0, 1, 1, 1, 1), intArrayOf(1), longArrayOf(50_000L, 60_000L, 70_000L, 80_000L))

                val cfg = GraphContextConfig.builder().maxWorkspaces(4).build()
                ImpulseContexts.withContext(v1, cfg) { ctx ->
                    val reachCypher = "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = \$seed RETURN b"
                    ctx.pinImpCypher(reachCypher, mapOf("\$seed" to "NODE"))
                    assertEquals(1, ctx.pinnedPlanCount())
                    assertEquals(1, ctx.cachedPlanCount())

                    // 1. impCypher — must hit pinnedPlans without compiling an ad-hoc duplicate
                    val reached =
                        ctx
                            .impCypher(reachCypher) {
                                bindNode("seed", 0L)
                            }.toBitSet()
                            .toSet()
                    assertEquals(setOf(2, 3), reached)
                    assertEquals(1, ctx.pinnedPlanCount())
                    assertEquals(1, ctx.cachedPlanCount())

                    // 2. impK with DECIMAL(10, 2)
                    val totalDec =
                        ctx
                            .impK(
                                """
                                bal : DECIMAL(10, 2) = load("User", "balance");
                                total = sum(bal);
                                """.trimIndent(),
                            ).toDecimal64()
                    assertEquals(0, totalDec.toBigDecimal().compareTo(BigDecimal("435.75")))

                    // 3. impScheme with bound Decimal64 parameter
                    val scm =
                        """
                        (query
                          (param ${'$'}min (decimal 10 2))
                          (let ([f0 (domain-all "User")]
                                [f1 (node-filter f0 (lambda (u) (>= (attr u "balance") ${'$'}min)))])
                            (collect :frontier-bitset "users" f1)))
                        """.trimIndent()
                    val filteredCount =
                        ctx
                            .impScheme(scm) {
                                bindDecimal64("min", "100.00".toDecimal64(10, 2))
                            }.count()
                    assertEquals(2L, filteredCount)

                    // 4. Async coroutine execution
                    val asyncRes =
                        ctx.impCypherAsync(reachCypher) {
                            bindNode("seed", 0L)
                        }
                    assertTrue(2 in asyncRes.toBitSet())

                    // 5. Pinned session + caller-owned workspace
                    val staleFrontier =
                        ctx.withSession { session ->
                            ctx.withWorkspace { ws ->
                                session
                                    .impCypher(reachCypher, workspace = ws) {
                                        bindNode("seed", 0L)
                                    }.toFrontier()
                            }
                        }

                    // 6. Blue/green swap + StaleEpochException verification + pinned plan survival
                    ctx.swap(v2)
                    assertEquals(2L, ctx.generation())
                    assertEquals(1, ctx.pinnedPlanCount())
                    ctx.clearPlanCache()
                    assertEquals(1, ctx.cachedPlanCount())
                    assertThrows(StaleEpochException::class.java) {
                        ctx.impCypher(reachCypher) {
                            bindFrontier("seed", staleFrontier)
                        }
                    }

                    val afterSwap =
                        ctx
                            .impCypher(reachCypher) {
                                bindNode("seed", 0L)
                            }.toBitSet()
                            .toSet()
                    assertEquals(setOf(1), afterSwap)
                    assertEquals(1, ctx.pinnedPlanCount())
                    assertEquals(1, ctx.cachedPlanCount())
                }
            } finally {
                Files.deleteIfExists(v1)
                Files.deleteIfExists(v2)
            }
        }
}
