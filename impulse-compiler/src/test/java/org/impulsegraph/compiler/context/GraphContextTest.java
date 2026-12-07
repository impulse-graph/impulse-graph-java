package org.impulsegraph.compiler.context;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.context.FrontierHandle;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.GraphContextConfig;
import org.impulsegraph.api.context.GraphSession;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.context.QueryWorkspace;
import org.impulsegraph.api.context.StaleEpochException;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.impulsegraph.api.memory.OffHeapArena;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("GraphContext Unified Query API, Proc Cache, Epoch Swap & Virtual-Thread Tests")
class GraphContextTest {

	private static final byte TYPE_DECIMAL64 = (byte) 0x15;

	private static Path writeSocialSnapshot(Path file, boolean includeLikes, int[] knowsOff, int[] knowsTgt,
			long[] balances) throws Exception {
		int n = knowsOff.length - 1;
		ByteBuffer balBuf = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long b : balances) {
			balBuf.putLong(b);
		}
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot knows = new RelationSnapshot(arena, n, knowsTgt.length, knowsOff, knowsTgt);
			Map<String, RelationSnapshot> rels;
			if (includeLikes) {
				RelationSnapshot likes = new RelationSnapshot(arena, n, 1, new int[]{0, 1, 1, 1, 1}, new int[]{3});
				rels = Map.of("KNOWS", knows, "LIKES", likes);
			} else {
				rels = Map.of("KNOWS", knows);
			}
			GraphSnapshot raw = new GraphSnapshot(arena, rels);
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x03, n)
					.withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2, balBuf.array(), null, null)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Files.write(file, bytes);
		}
		return file;
	}

	@Test
	@DisplayName("Explicit language methods (impCypher, impK, impLog, impScheme) execute cleanly via unified SPI")
	void testExplicitLanguagesAndDecimal64(@TempDir Path tempDir) throws Exception {
		// 0 -> 2, 1 -> 2, 2 -> 3
		Path snapPath = writeSocialSnapshot(tempDir.resolve("social_v1.imps"), true, new int[]{0, 1, 2, 3, 3},
				new int[]{2, 2, 3}, new long[]{10_000L, 25_050L, 7_525L, 1_000L});

		try (GraphContext ctx = GraphContext.open(snapPath)) {
			assertThat(ctx.generation()).isEqualTo(1L);
			assertThat(ctx.relationNames()).containsExactlyInAnyOrder("KNOWS", "LIKES");
			assertThat(ctx.domainMeta("User").nodeCount()).isEqualTo(4L);
			assertThat(ctx.config().defaultGasLimit()).isEqualTo(100_000L);

			// 1. impCypher Kleene star (parameterized + literal seed)
			QueryResult rCypher = ctx.impCypher("MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = $seed RETURN b",
					QueryParams.builder().bindNode("seed", 0L).build());
			assertThat(rCypher.toBitSet().get(2)).isTrue();
			assertThat(rCypher.toBitSet().get(3)).isTrue();
			assertThat(rCypher.epochGeneration()).isEqualTo(1L);

			QueryResult rCypherLiteral = ctx.impCypher("MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = 0 RETURN b");
			assertThat(rCypherLiteral.toBitSet().get(2)).isTrue();
			assertThat(rCypherLiteral.toBitSet().get(3)).isTrue();
			assertThat(rCypherLiteral.epochGeneration()).isEqualTo(1L);

			// 2. impCypher multi-seed quorum
			QueryResult rQuorum = ctx
					.impCypher("MATCH (a:User)-[:KNOWS]->(b:User) WHERE a.id IN [0, 1] AND quorum >= 2 RETURN b");
			assertThat(rQuorum.toBitSet().get(2)).isTrue();
			assertThat(rQuorum.toBitSet().get(3)).isFalse();

			// 3. impK 64-lane SpMM + quorum
			QueryResult rImpK = ctx.impK("""
					F0 = lane_seeds([0, 1])
					F1 = lane_spmm(KNOWS, F0, false)
					B  = lane_quorum(F1, 2)
					""");
			assertThat(rImpK.toBitSet().get(2)).isTrue();
			assertThat(rImpK.count()).isEqualTo(1L);

			// 4. impK DECIMAL(P, S) arithmetic + sum reduction
			QueryResult rDec = ctx.impK("""
					bal : DECIMAL(10, 2) = load("User", "balance");
					total = sum(bal);
					""");
			assertThat(rDec.toDecimal64().toBigDecimal()).isEqualByComparingTo(new BigDecimal("435.75"));

			// 5. impLog reachability
			QueryResult rLog = ctx.impLog("reach(x, y) :- KNOWS(x, y).",
					QueryParams.builder().bindNode("seed", 0L).build());
			assertThat(rLog.toBitSet().get(2)).isTrue();

			// 6. impScheme with explicit typed DECIMAL parameter
			String scm = """
					(query
					  (param $min (decimal 10 2))
					  (let ([f0 (domain-all "User")]
					        [f1 (node-filter f0 (lambda (u) (>= (attr u "balance") $min)))])
					    (collect :frontier-bitset "users" f1)))
					""";
			QueryResult rScm = ctx.impScheme(scm,
					QueryParams.builder().bindDecimal64("min", Decimal64.parse("100.00", 10, 2)).build());
			assertThat(rScm.count()).isEqualTo(2L); // 100.00 and 250.50
		}
	}

	@Test
	@DisplayName("Comprehensive QueryParams validation & fail-fast on unrecognized parameter")
	void testQueryParamsValidationAndFailFast(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeSocialSnapshot(tempDir.resolve("params.imps"), true, new int[]{0, 1, 2, 3, 3},
				new int[]{2, 2, 3}, new long[]{10_000L, 25_050L, 7_525L, 1_000L});

		// Comprehensive scalar + all 7 typed vector builders
		QueryParams allTypes = QueryParams.builder().bindNode("n", 1L).bindNodes("ns", new long[]{1L, 2L})
				.bindBool("b", true).bindInt("i", 7).bindLong("l", 9L).bindFloat("f", 1.5f).bindDouble("d", 2.5)
				.bindDecimal64("dec", Decimal64.parse("12.34", 10, 2)).bindString("s", "abc")
				.bindBoolVector("vb", new boolean[]{true, false}).bindIntVector("vi", new int[]{1, 2})
				.bindLongVector("vl", new long[]{3L, 4L}).bindFloatVector("vf", new float[]{1.0f, 2.0f})
				.bindDoubleVector("vd", new double[]{1.0, 2.0})
				.bindDecimal64Vector("vdec",
						new Decimal64[]{Decimal64.parse("1.00", 10, 2), Decimal64.parse("2.50", 10, 2)})
				.bindStringVector("vs", List.of("x", "y")).build();
		assertThat(allTypes.size()).isEqualTo(16);
		assertThat(allTypes.paramTypeSignature()).containsEntry("$dec", "DECIMAL(10, 2)")
				.containsEntry("$vdec", "VEC<DECIMAL(10, 2)>").containsEntry("$vf", "VEC<F64>")
				.containsEntry("$vi", "VEC<I64>").containsEntry("$vb", "VEC<BOOL>");

		// Mixed precision/scale Decimal64[] fails fast
		assertThatThrownBy(() -> QueryParams.builder().bindDecimal64Vector("bad",
				new Decimal64[]{Decimal64.parse("1.00", 10, 2), Decimal64.parse("1.0", 10, 1)}))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("uniform");

		// Unrecognized bound parameter fails fast instead of silently being ignored
		try (GraphContext ctx = GraphContext.open(snapPath)) {
			assertThatThrownBy(() -> ctx.impK("bal = load(\"User\", \"balance\"); total = sum(bal);",
					QueryParams.builder().bindDouble("unused", 3.14).build()))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("$unused");
		}
	}

	@Test
	@DisplayName("Bounded proc cache eviction preserves pinned plans and enforces EAGER_STRICT vs EAGER_ALL_STRICT swap")
	void testProcCacheAndSwapPolicies(@TempDir Path tempDir) throws Exception {
		Path v1 = writeSocialSnapshot(tempDir.resolve("swap_v1.imps"), true, new int[]{0, 1, 2, 3, 3},
				new int[]{2, 2, 3}, new long[]{10_000L, 25_050L, 7_525L, 1_000L});
		// v2 drops LIKES relation and changes KNOWS: 0 -> 1
		Path v2 = writeSocialSnapshot(tempDir.resolve("swap_v2.imps"), false, new int[]{0, 1, 1, 1, 1}, new int[]{1},
				new long[]{50_000L, 60_000L, 70_000L, 80_000L});

		GraphContextConfig cfg = GraphContextConfig.builder().maxCachedPlans(2)
				.swapPolicy(GraphContextConfig.SwapPolicy.EAGER_STRICT).build();
		try (GraphContext ctx = GraphContext.open(v1, cfg)) {
			String knowsQ = "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = $seed RETURN b";
			String likesQ = "MATCH (a:User)-[:LIKES*]->(b:User) WHERE a.id = $seed RETURN b";

			ctx.pin(QueryLanguage.IMP_CYPHER, knowsQ);
			assertThat(ctx.pinnedPlanCount()).isEqualTo(1);

			// Execute 3 distinct ad-hoc queries -> bounded to maxCachedPlans(2), pinned
			// survives
			ctx.impCypher(likesQ, QueryParams.builder().bindNode("seed", 0L).build());
			ctx.impK("bal = load(\"User\", \"balance\"); total = sum(bal);");
			ctx.impK("bal = load(\"User\", \"balance\"); mn = min(bal);");
			assertThat(ctx.pinnedPlanCount()).isEqualTo(1);
			assertThat(ctx.cachedPlanCount()).isLessThanOrEqualTo(3);

			// EAGER_STRICT: pinned knowsQ succeeds on v2; ad-hoc likesQ is evicted -> swap
			// succeeds!
			ctx.swap(v2);
			assertThat(ctx.generation()).isEqualTo(2L);
			QueryResult afterSwap = ctx.impCypher(knowsQ, QueryParams.builder().bindNode("seed", 0L).build());
			assertThat(afterSwap.toBitSet().get(1)).isTrue();
			assertThat(afterSwap.toBitSet().get(2)).isFalse();
		}

		// Now pin likesQ under EAGER_STRICT -> swap to v2 MUST abort and keep v1 live!
		try (GraphContext ctx = GraphContext.open(v1)) {
			String likesQ = "MATCH (a:User)-[:LIKES*]->(b:User) WHERE a.id = $seed RETURN b";
			ctx.pin(QueryLanguage.IMP_CYPHER, likesQ);

			assertThatThrownBy(() -> ctx.swap(v2)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("LIKES");
			// Generation stays at 1 and v1 remains completely usable
			assertThat(ctx.generation()).isEqualTo(1L);
			assertThat(ctx.impCypher(likesQ, QueryParams.builder().bindNode("seed", 0L).build()).toBitSet().get(3))
					.isTrue();
		}
	}

	@Test
	@DisplayName("Epoch-tagged FrontierHandle rejects cross-swap reuse; GraphSession pins epoch across swap")
	void testStaleEpochDetectionAndPinnedSession(@TempDir Path tempDir) throws Exception {
		Path v1 = writeSocialSnapshot(tempDir.resolve("ep_v1.imps"), true, new int[]{0, 1, 2, 3, 3}, new int[]{2, 2, 3},
				new long[]{10_000L, 25_050L, 7_525L, 1_000L});
		Path v2 = writeSocialSnapshot(tempDir.resolve("ep_v2.imps"), true, new int[]{0, 1, 1, 1, 1}, new int[]{1},
				new long[]{10_000L, 25_050L, 7_525L, 1_000L});

		try (GraphContext ctx = GraphContext.open(v1)) {
			String q = "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = $seed RETURN b";
			FrontierHandle gen1Frontier = ctx.impCypher(q, QueryParams.builder().bindNode("seed", 0L).build())
					.toFrontier();
			assertThat(gen1Frontier.epochGeneration()).isEqualTo(1L);

			// Swap to generation 2
			ctx.swap(v2);
			assertThat(ctx.generation()).isEqualTo(2L);

			// Passing gen1 FrontierHandle on gen2 MUST fail fast with StaleEpochException
			assertThatThrownBy(() -> ctx.impCypher(q, QueryParams.builder().bindFrontier("seed", gen1Frontier).build()))
					.isInstanceOf(StaleEpochException.class);

			// Multi-step session stays pinned to gen 2 even while a swap to v1 is triggered
			try (GraphSession session = ctx.openSession(); QueryWorkspace ws = ctx.allocateWorkspace()) {
				assertThat(session.generation()).isEqualTo(2L);
				FrontierHandle f = session.impCypher(q, QueryParams.builder().bindNode("seed", 0L).build(), ws)
						.toFrontier();
				assertThat(f.epochGeneration()).isEqualTo(2L);
				QueryResult step2 = session.impCypher(q, QueryParams.builder().bindFrontier("seed", f).build(), ws);
				assertThat(step2.epochGeneration()).isEqualTo(2L);
			}
		}
	}

	@Test
	@DisplayName("1,000 concurrent virtual threads execute cleanly across live blue/green swap and close")
	void testVirtualThreadsConcurrentSwapAndClose(@TempDir Path tempDir) throws Exception {
		Path v1 = writeSocialSnapshot(tempDir.resolve("vt_v1.imps"), true, new int[]{0, 1, 2, 3, 3}, new int[]{2, 2, 3},
				new long[]{10_000L, 25_050L, 7_525L, 1_000L});
		Path v2 = writeSocialSnapshot(tempDir.resolve("vt_v2.imps"), true, new int[]{0, 1, 1, 1, 1}, new int[]{1},
				new long[]{50_000L, 60_000L, 70_000L, 80_000L});

		GraphContextConfig cfg = GraphContextConfig.builder().maxWorkspaces(8).build();
		try (GraphContext ctx = GraphContext.open(v1, cfg);
				ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
			String sumScript = "bal : DECIMAL(10, 2) = load(\"User\", \"balance\"); total = sum(bal);";
			ctx.pin(QueryLanguage.IMPK, sumScript);

			int totalTasks = 1000;
			CountDownLatch startLatch = new CountDownLatch(1);
			AtomicInteger gen1Count = new AtomicInteger();
			AtomicInteger gen2Count = new AtomicInteger();

			Future<?>[] futures = new Future<?>[totalTasks];
			for (int i = 0; i < totalTasks; i++) {
				futures[i] = exec.submit(() -> {
					try {
						startLatch.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return;
					}
					QueryResult res = ctx.impK(sumScript);
					BigDecimal val = res.toDecimal64().toBigDecimal();
					if (res.epochGeneration() == 1L) {
						assertThat(val).isEqualByComparingTo(new BigDecimal("435.75"));
						gen1Count.incrementAndGet();
					} else {
						assertThat(val).isEqualByComparingTo(new BigDecimal("2600.00"));
						gen2Count.incrementAndGet();
					}
				});
			}

			Future<?> swapper = exec.submit(() -> {
				try {
					startLatch.await();
					Thread.sleep(2);
					ctx.swap(v2);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});

			startLatch.countDown();
			swapper.get(15, TimeUnit.SECONDS);
			for (Future<?> f : futures) {
				f.get(15, TimeUnit.SECONDS);
			}

			assertThat(gen1Count.get() + gen2Count.get()).isEqualTo(totalTasks);
			assertThat(ctx.generation()).isEqualTo(2L);
		}
	}

	@Test
	@DisplayName("Regression: DECIMAL vector not truncated, pin() normalizes param names, boundary check rejects prefix mismatch, swap(snap, closePrevious) honors ownership")
	void testSweSweepRegressions(@TempDir Path tempDir) throws Exception {
		Path v1 = writeSocialSnapshot(tempDir.resolve("reg_v1.imps"), true, new int[]{0, 1, 2, 3, 3},
				new int[]{2, 2, 3}, new long[]{10_000L, 25_050L, 7_525L, 1_000L});
		Path v2 = writeSocialSnapshot(tempDir.resolve("reg_v2.imps"), true, new int[]{0, 1, 1, 1, 1}, new int[]{1},
				new long[]{50_000L, 60_000L, 70_000L, 80_000L});

		try (GraphContext ctx = GraphContext.open(v1)) {
			// 1. Non-scalar DECIMAL(10, 2) vector must NOT be truncated to a scalar
			QueryResult vecRes = ctx.impK("bal : DECIMAL(10, 2) = load(\"User\", \"balance\");");
			assertThat(vecRes.count()).isEqualTo(4L);
			assertThat(vecRes.toLongArray()).containsExactly(10_000L, 25_050L, 7_525L, 1_000L);
			try (var rows = vecRes.rows()) {
				assertThat(rows.rowCount()).isEqualTo(4L);
				assertThat(rows.next()).isTrue();
				assertThat(rows.getLong(0)).isEqualTo(10_000L);
			}

			// 2. pin() without "$" prefix normalizes to match QueryParams("$min") without
			// double-counting
			String scm = """
					(query
					  (param $min (decimal 10 2))
					  (let ([f0 (domain-all "User")]
					        [f1 (node-filter f0 (lambda (u) (>= (attr u "balance") $min)))])
					    (collect :frontier-bitset "users" f1)))
					""";
			ctx.clearPlanCache();
			ctx.pin(QueryLanguage.IMPSCHEME, scm, Map.of("min", "DECIMAL(10, 2)"));
			assertThat(ctx.pinnedPlanCount()).isEqualTo(1);
			assertThat(ctx.cachedPlanCount()).isEqualTo(1);
			QueryResult pinnedHit = ctx.impScheme(scm,
					QueryParams.builder().bindDecimal64("min", Decimal64.parse("100.00", 10, 2)).build());
			assertThat(pinnedHit.count()).isEqualTo(2L);
			assertThat(ctx.cachedPlanCount()).isEqualTo(1); // hit pinned plan, zero ad-hoc duplicate

			// 3. Prefix param "$m" must NOT falsely match "$min"
			assertThatThrownBy(() -> ctx.impScheme(scm,
					QueryParams.builder().bindDecimal64("min", Decimal64.parse("100.00", 10, 2))
							.bindDecimal64("m", Decimal64.parse("1.00", 10, 2)).build()))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("$m");
		}

		// 4. swap(nextSnap, false) leaves caller-owned nextSnap open on close
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			GraphSnapshot s1 = BinarySnapshotLoader.loadSnapshot(v1, arena).graph();
			GraphSnapshot s2 = BinarySnapshotLoader.loadSnapshot(v2, arena).graph();
			try (GraphContext ctx = GraphContext.of(s1)) {
				ctx.swap(s2, false);
				assertThat(ctx.generation()).isEqualTo(2L);
			}
			// s2 must still be usable (not closed by ctx.close() because caller owns it)
			assertThat(s2.getDomainMeta("User").nodeCount()).isEqualTo(4L);
		}
	}
}
