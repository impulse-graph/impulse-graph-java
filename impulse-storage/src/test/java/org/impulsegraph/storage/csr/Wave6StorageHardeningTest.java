package org.impulsegraph.storage.csr;

import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.meta.DomainMeta;
import org.impulsegraph.api.meta.IndexMeta;
import org.impulsegraph.api.stats.RelationStatistics;
import org.impulsegraph.api.util.ImpulseTestControl;
import org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11;
import org.impulsegraph.storage.stats.RelationStatisticsCalculator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Wave 6 Storage Hardening & Seam 1 Regression Suite")
class Wave6StorageHardeningTest {

	@BeforeEach
	void setUp() {
		ImpulseTestControl.resetAll();
		ImpulseTestControl.setAssertionsEnabled(true);
		ImpulseTestControl.setAuditEnabled(true);
		ImpulseTestControl.setNeverCorrupt(false);
	}

	@AfterEach
	void tearDown() {
		ImpulseTestControl.resetAll();
	}

	private static int computeCrc16(byte[] data, int off, int len) {
		int crc = 0xFFFF;
		for (int i = off; i < off + len; i++) {
			crc ^= (data[i] & 0xFF) << 8;
			for (int j = 0; j < 8; j++) {
				if ((crc & 0x8000) != 0) {
					crc = (crc << 1) ^ 0x1021;
				} else {
					crc <<= 1;
				}
			}
		}
		return crc & 0xFFFF;
	}

	private static void recomputeHeaderCrc(byte[] snap) {
		int crc = computeCrc16(snap, 0, 0x3E);
		ByteBuffer.wrap(snap).order(ByteOrder.LITTLE_ENDIAN).putShort(0x3E, (short) crc);
	}

	private static byte[] sha256(byte[] data, int off, int len) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		md.update(data, off, len);
		return md.digest();
	}

	private static long locateRelCatalogStart(byte[] snap) {
		ByteBuffer bb = ByteBuffer.wrap(snap).order(ByteOrder.LITTLE_ENDIAN);
		int ver = Short.toUnsignedInt(bb.getShort(4));
		long dataOff = Integer.toUnsignedLong(bb.getInt(6));
		long fdo = bb.getLong(30);
		long dirOff = fdo > 0 ? fdo : dataOff;
		int domCount = Short.toUnsignedInt(bb.getShort(10));
		int strBytes = bb.getInt((int) dirOff);
		long pos = 4L + strBytes;
		if ((pos & 127L) != 0L) {
			pos = (pos + 127L) & ~127L;
		}
		for (int i = 0; i < domCount; i++) {
			if (ver >= 10) {
				int ac = Short.toUnsignedInt(bb.getShort((int) (dirOff + pos + 16)));
				pos += 32L + ac * 44L;
			} else {
				pos += 16L;
			}
		}
		if ((pos & 127L) != 0L) {
			pos = (pos + 127L) & ~127L;
		}
		return dirOff + pos;
	}

	private static byte[] buildBasicSnapshot(short version) {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot rel = new RelationSnapshot(arena, 3, 3, new int[]{0, 2, 3, 3}, new int[]{1, 2, 0});
			GraphSnapshot graph = new GraphSnapshot(arena, Map.of("follows", rel));
			return new DefaultSnapshotBuilder().withVersion(version).withDomain(0, "User", (byte) 0x03, 3L)
					.withRelationDomain("follows", 0, 0).withCsc(true).withCoo(version >= 11)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC, version,
							graph, Map.of(), Map.of(), Map.of(), Map.of()));
		}
	}

	// =========================================================================
	// CRIT-07: GraphSnapshot.exitQuery() never underflows to -1L
	// =========================================================================

	@Test
	@DisplayName("CRIT-07: GraphSnapshot.exitQuery() throws at 0 without writing -1L and preserves close semantics")
	void testGraphSnapshotExitQueryNoUnderflow() {
		OffHeapArena arena = OffHeapArena.ofShared();
		GraphSnapshot snap = new GraphSnapshot(arena, Map.of());

		assertEquals(0L, snap.getActiveQueryCount());
		assertThrows(IllegalStateException.class, snap::exitQuery);
		assertEquals(0L, snap.getActiveQueryCount(), "activeQueryCount must stay 0 (never -1)");

		// Subsequent enterQuery + close must keep arena alive until matching exitQuery
		snap.enterQuery();
		assertEquals(1L, snap.getActiveQueryCount());
		snap.close();
		assertTrue(arena.isAlive(), "Arena must remain alive while active query holds lease");
		snap.exitQuery();
		assertEquals(0L, snap.getActiveQueryCount());
		assertFalse(arena.isAlive(), "Arena must close when last active query exits after retire");
	}

	// =========================================================================
	// HIGH-03: GraphSnapshot.closeArenaOnce() confined-arena wrong-thread recovery
	// =========================================================================

	@Test
	@DisplayName("HIGH-03: GraphSnapshot resets arenaClosed on WrongThreadException so owning thread can still close")
	void testGraphSnapshotCloseArenaWrongThreadRecovery() throws Exception {
		OffHeapArena confined = OffHeapArena.ofConfined();
		GraphSnapshot snap = new GraphSnapshot(confined, Map.of());

		AtomicReference<Throwable> threadError = new AtomicReference<>();
		Thread other = new Thread(() -> {
			try {
				snap.close();
			} catch (Throwable t) {
				threadError.set(t);
			}
		});
		other.start();
		other.join(5000);

		assertInstanceOf(WrongThreadException.class, threadError.get(),
				"Closing confined arena from non-owning thread must propagate WrongThreadException");
		assertTrue(confined.isAlive(), "Confined arena must remain alive after failed wrong-thread close");

		// Now owning thread closes cleanly without getting stuck on arenaClosed == true
		snap.close();
		assertFalse(confined.isAlive(), "Owning thread close must succeed after wrong-thread attempt");
	}

	// =========================================================================
	// HIGH-12: GraphSnapshot two-pass relationsById & empty maxNodeCount == 0
	// =========================================================================

	@Test
	@DisplayName("HIGH-12: GraphSnapshot two-pass relationsById preserves slot 0 and empty maxNodeCount is 0")
	void testGraphSnapshotTwoPassRelationsByIdAndEmptyMaxNodeCount() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot empty = new GraphSnapshot(arena, Map.of());
			assertEquals(0, empty.getMaxNodeCount(), "Empty GraphSnapshot maxNodeCount must be 0, not 1024*1024");

			// Unassigned relationId (-1) precedes explicit relationId (0) in map order
			RelationSnapshot unassigned = new RelationSnapshot(arena, 2, 1, new int[]{0, 1, 1}, new int[]{1});
			RelationSnapshot explicitZero = new RelationSnapshot(arena, 3, 1, new int[]{0, 1, 1, 1}, new int[]{2});
			explicitZero.setCatalogMetadata(0, 0, 0, (byte) 0, 0L, null);

			Map<String, RelationSnapshot> ordered = new LinkedHashMap<>();
			ordered.put("unassigned_first", unassigned);
			ordered.put("explicit_zero_second", explicitZero);

			GraphSnapshot snap = new GraphSnapshot(arena, ordered);
			assertSame(explicitZero, snap.getRelationSnapshot(0),
					"Pass 1 must reserve slot 0 for explicit relationId=0");
			assertSame(unassigned, snap.getRelationSnapshot(1),
					"Pass 2 must place unassigned relation into free slot 1");
			assertEquals(3, snap.getMaxNodeCount());
		}
	}

	// =========================================================================
	// CRIT-08: Strict §6.3 SHA-256 verification (canonical, legacy, fail-fast)
	// =========================================================================

	@Test
	@DisplayName("CRIT-08: verifyChecksum validates canonical impulse.sha256, legacy 32B digest, and fails fast when missing or corrupt")
	void testChecksumVerificationFailFastAndCanonicalAndLegacyDigest() throws Exception {
		byte[] validV11 = buildBasicSnapshot((short) 11);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// 1. Canonical impulse.sha256 passes
			BinarySnapshotLoader.LoadedSnapshot ok = BinarySnapshotLoader.loadSnapshot(validV11, arena, true);
			assertNotNull(ok);
			assertNotNull(ok.getMetadata("impulse.sha256"));
			assertEquals(64, ok.getMetadata("impulse.sha256").length());

			// 2. Corrupted payload byte fails fast
			byte[] badPayload = validV11.clone();
			badPayload[100] ^= 0x01; // reserved header byte after CRC-16 (0..61), inside [0, footerStart)
			assertThrows(IllegalArgumentException.class,
					() -> BinarySnapshotLoader.loadSnapshot(badPayload, arena, true));

			// 3. Corrupted hex digest fails fast
			byte[] badHex = validV11.clone();
			int footerLen = (int) ByteBuffer.wrap(badHex).order(ByteOrder.LITTLE_ENDIAN).getLong(badHex.length - 16);
			int footerStart = badHex.length - footerLen;
			int digestIdx = new String(badHex, footerStart, footerLen, StandardCharsets.ISO_8859_1)
					.indexOf("impulse.sha256");
			assertTrue(digestIdx >= 0);
			int valStart = footerStart + digestIdx + "impulse.sha256".length() + 4;
			badHex[valStart] = (badHex[valStart] == '0') ? (byte) '1' : (byte) '0';
			assertThrows(IllegalArgumentException.class, () -> BinarySnapshotLoader.loadSnapshot(badHex, arena, true));

			// 4. Footer with NO impulse.sha256 and NO trailing 32B digest fails fast when
			// verifyChecksum=true
			ByteArrayOutputStream noDigestOut = new ByteArrayOutputStream();
			noDigestOut.write(validV11, 0, footerStart);
			ByteBuffer emptyFooter = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
			emptyFooter.putInt(0); // count = 0
			emptyFooter.putLong(20L); // footerLen = 20
			emptyFooter.putInt(11);
			emptyFooter.putInt(BinarySnapshotLoader.SNAPSHOT_MAGIC);
			noDigestOut.write(emptyFooter.array());
			byte[] unsignedWithFooter = noDigestOut.toByteArray();
			assertNotNull(BinarySnapshotLoader.loadSnapshot(unsignedWithFooter, arena, false));
			assertThrows(IllegalArgumentException.class,
					() -> BinarySnapshotLoader.loadSnapshot(unsignedWithFooter, arena, true));

			// 5. Snapshot with NO footer at all fails fast when verifyChecksum=true
			byte[] noFooter = java.util.Arrays.copyOf(validV11, footerStart);
			assertNotNull(BinarySnapshotLoader.loadSnapshot(noFooter, arena, false));
			assertThrows(IllegalArgumentException.class,
					() -> BinarySnapshotLoader.loadSnapshot(noFooter, arena, true));

			// 6. Legacy raw 32-byte trailing SHA-256 digest passes when valid and fails
			// when payload mutated
			byte[] digest32 = sha256(validV11, 0, footerStart);
			ByteArrayOutputStream legacyOut = new ByteArrayOutputStream();
			legacyOut.write(validV11, 0, footerStart);
			ByteBuffer countBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0);
			legacyOut.write(countBuf.array());
			legacyOut.write(digest32);
			ByteBuffer legacyTrailer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
			legacyTrailer.putLong(4L + 32L + 16L);
			legacyTrailer.putInt(11);
			legacyTrailer.putInt(BinarySnapshotLoader.SNAPSHOT_MAGIC);
			legacyOut.write(legacyTrailer.array());
			byte[] legacySigned = legacyOut.toByteArray();
			assertNotNull(BinarySnapshotLoader.loadSnapshot(legacySigned, arena, true));

			byte[] legacyCorrupt = legacySigned.clone();
			legacyCorrupt[100] ^= 0x04;
			assertThrows(IllegalArgumentException.class,
					() -> BinarySnapshotLoader.loadSnapshot(legacyCorrupt, arena, true));
		}
	}

	// =========================================================================
	// HIGH-08: validateSectionBounds enforces offset >= 4096L (no Page 0 aliasing)
	// =========================================================================

	@Test
	@DisplayName("HIGH-08: Section offset < 4096 (aliasing Page 0 header) rejected even when 128B-aligned")
	void testSectionOffsetBelow4096Rejected() {
		byte[] base = buildBasicSnapshot((short) 11);
		long relStart = locateRelCatalogStart(base);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			for (long badOff : new long[]{128L, 256L, 3968L}) {
				byte[] mutated = base.clone();
				ByteBuffer.wrap(mutated).order(ByteOrder.LITTLE_ENDIAN)
						.putLong((int) (relStart + ImpulseLayoutsV0_11.REL_OFF_CSR_ROW_OFF_OFFSET), badOff);
				assertThrows(IllegalArgumentException.class,
						() -> BinarySnapshotLoader.loadSnapshot(mutated, arena, false),
						"Expected rejection for Page-0-aliasing section offset " + badOff);
			}
		}
	}

	// =========================================================================
	// HIGH-09: Manifest symlink escape rejection + non-clobbering merge + index
	// preservation
	// =========================================================================

	@Test
	@DisplayName("HIGH-09: loadFromManifest rejects symlink escapes and preserves colliding ID 0 + indices across tablespaces")
	void testManifestSymlinkEscapeAndMultiTablespaceMerge(@TempDir Path tmpDir) throws Exception {
		Path manifestRoot = Files.createDirectory(tmpDir.resolve("manifest_root"));
		Path outsideDir = Files.createDirectory(tmpDir.resolve("outside_secret"));

		// Build tablespace A: Domain 0 ("User", with INT64 attr "age" + ZoneMap index),
		// Relation 0 ("follows")
		byte[] tsABytes;
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot follows = new RelationSnapshot(arena, 3, 2, new int[]{0, 1, 2, 2}, new int[]{1, 2});
			GraphSnapshot gA = new GraphSnapshot(arena, Map.of("follows", follows));
			ByteBuffer ageBuf = ByteBuffer.allocate(3 * 8).order(ByteOrder.LITTLE_ENDIAN).putLong(20).putLong(30)
					.putLong(40);
			tsABytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x03, 3L)
					.withDomainAttribute(0, "age", (byte) 0x04, 1, ageBuf.array(), null, null)
					.withDomainZoneMapIndex(0, "age").withRelationDomain("follows", 0, 0).withCsc(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, gA, Map.of(), Map.of(), Map.of(), Map.of("tsA", "yes")));
		}

		// Build tablespace B: Domain 0 ("Item", collides with local ID 0! with INT64
		// attr "price" + ZoneMap index), Relation 0 ("related_item", collides with ID
		// 0!)
		byte[] tsBBytes;
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot related = new RelationSnapshot(arena, 2, 1, new int[]{0, 1, 1}, new int[]{1});
			GraphSnapshot gB = new GraphSnapshot(arena, Map.of("related_item", related));
			ByteBuffer priceBuf = ByteBuffer.allocate(2 * 8).order(ByteOrder.LITTLE_ENDIAN).putLong(100).putLong(200);
			tsBBytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Item", (byte) 0x03, 2L)
					.withDomainAttribute(0, "price", (byte) 0x04, 1, priceBuf.array(), null, null)
					.withDomainZoneMapIndex(0, "price").withRelationDomain("related_item", 0, 0).withCsc(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, gB, Map.of(), Map.of(), Map.of(), Map.of("tsB", "yes")));
		}

		// 1. Symlink escape test
		Path outsideFile = outsideDir.resolve("escaped.imps");
		Files.write(outsideFile, tsABytes);
		Path symlinkInside = manifestRoot.resolve("link_escape.imps");
		Files.createSymbolicLink(symlinkInside, outsideFile);
		Path escapeManifest = manifestRoot.resolve("escape.yaml");
		Files.writeString(escapeManifest, """
				tablespaces:
				  escaped:
				    file: link_escape.imps
				relations:
				  follows:
				    tablespace: escaped
				    source: User
				    target: User
				""");
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			assertThrows(SecurityException.class, () -> BinarySnapshotLoader.loadFromManifest(escapeManifest, arena));
		}

		// 2. Non-clobbering merge + index preservation test
		Files.write(manifestRoot.resolve("a.imps"), tsABytes);
		Files.write(manifestRoot.resolve("b.imps"), tsBBytes);
		Path mergedManifest = manifestRoot.resolve("merged.yaml");
		Files.writeString(mergedManifest, """
				tablespaces:
				  ts_a:
				    file: a.imps
				  ts_b:
				    file: b.imps
				relations:
				  follows:
				    tablespace: ts_a
				    source: User
				    target: User
				  related_item:
				    tablespace: ts_b
				    source: Item
				    target: Item
				""");

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot merged = BinarySnapshotLoader.loadFromManifest(mergedManifest, arena);
			assertEquals(2, merged.domainCount(), "Both User and Item domains must be preserved without clobbering 0");
			assertEquals(2, merged.relationCount(),
					"Both follows and related_item relations must be preserved without clobbering 0");
			BinarySnapshotLoader.LoadedDomain userDom = merged.getDomain("User");
			BinarySnapshotLoader.LoadedDomain itemDom = merged.getDomain("Item");
			assertNotNull(userDom);
			assertNotNull(itemDom);
			assertNotEquals(userDom.domainId(), itemDom.domainId(), "Colliding local domain ID 0 must be remapped");

			RelationSnapshot followsRel = merged.graph().getRelationSnapshot("follows");
			RelationSnapshot relatedRel = merged.graph().getRelationSnapshot("related_item");
			assertNotNull(followsRel);
			assertNotNull(relatedRel);
			assertNotEquals(followsRel.getRelationId(), relatedRel.getRelationId(),
					"Colliding local relation ID 0 must be remapped");
			assertEquals(itemDom.domainId(), relatedRel.getSrcDomainId());
			assertEquals(itemDom.domainId(), relatedRel.getTgtDomainId());

			// Indices preserved and domain IDs remapped
			assertEquals(2, merged.indices().size(), "Secondary indices from both tablespaces must be preserved");
			List<IndexMeta> indexMetas = merged.graph().getSecondaryIndexMetas();
			assertEquals(2, indexMetas.size());
			assertEquals(userDom.domainId(), indexMetas.get(0).domainId());
			assertEquals(itemDom.domainId(), indexMetas.get(1).domainId());
		}
	}

	// =========================================================================
	// HIGH-10: Virtual relation copyTargetsSimdFilteredFloat rejection
	// =========================================================================

	@Test
	@DisplayName("HIGH-10: Virtual union relation rejects copyTargetsSimdFilteredFloat with non-null attrSegment")
	void testVirtualRelationRejectsFilteredFloatWithAttrSegment() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot child = new RelationSnapshot(arena, 2, 2, new int[]{0, 2, 2}, new int[]{0, 1});
			RelationSnapshot virtualRel = new RelationSnapshot(arena, 2, 0, OffHeapSlice.NULL, OffHeapSlice.NULL);
			virtualRel.setCatalogMetadata(5, 0, 0, (byte) 0, 0x04L, new int[]{0});
			virtualRel.setComponentRelations(new RelationSnapshot[]{child});

			OffHeapSlice attr = arena.allocate(8L, 4L);
			attr.setFloatAtIndexLE(0, 1.0f);
			attr.setFloatAtIndexLE(1, 5.0f);
			OffHeapBitSet bs = new OffHeapBitSet(arena, 4);

			assertThrows(UnsupportedOperationException.class, () -> virtualRel.copyTargetsSimdFilteredFloat(0, attr,
					2.0f, org.impulsegraph.api.RelationSnapshot.CMP_GT, bs));

			// NULL attrSegment still delegates unfiltered traversal cleanly
			virtualRel.copyTargetsSimdFilteredFloat(0, OffHeapSlice.NULL, 0.0f, (byte) 0, bs);
			assertTrue(bs.get(0));
			assertTrue(bs.get(1));
		}
	}

	// =========================================================================
	// HIGH-11: DefaultSnapshotBuilder bipartite mixed-width CSC + cscEdgeIds + LE
	// COO + denseIdWidth + 0-edge CSC + v0.11 round-trip
	// =========================================================================

	@Test
	@DisplayName("HIGH-11 + v0.11: Bipartite mixed-width (2B->4B) CSR+CSC+cscEdgeIds+COO, preserved denseIdWidth, and 0-edge CSC round-trip")
	void testBipartiteMixedWidthV011RoundTrip() {
		byte[] bytes;
		try (OffHeapArena buildArena = OffHeapArena.ofConfined()) {
			// User (3 nodes, 2B dense ID) -> Item (5 nodes, 4B dense ID), 4 edges:
			// u=0 -> [2, 4] (e=0,1), u=1 -> [4] (e=2), u=2 -> [0] (e=3)
			OffHeapSlice csrOff = buildArena.allocate(4L * 4L, 4L);
			csrOff.copyFromIntArrayLE(new int[]{0, 2, 3, 4}, 0, 0L, 4);
			OffHeapSlice csrCol = buildArena.allocate(4L * 4L, 4L);
			csrCol.copyFromIntArrayLE(new int[]{2, 4, 4, 0}, 0, 0L, 4);
			OffHeapSlice weights = buildArena.allocate(4L * 4L, 4L);
			weights.setFloatAtIndexLE(0, 10.5f);
			weights.setFloatAtIndexLE(1, 20.5f);
			weights.setFloatAtIndexLE(2, 30.5f);
			weights.setFloatAtIndexLE(3, 40.5f);

			RelationSnapshot bought = new RelationSnapshot(buildArena, 3, 4, csrOff, csrCol, OffHeapSlice.NULL,
					OffHeapSlice.NULL, List.of(weights), List.of(), (byte) 2, (byte) 4, (byte) 4);
			bought.setTargetNodeCount(5);
			bought.setAttributeNames(List.of("price"));
			bought.setAttributeTypeCodes(List.of((byte) 0x06));

			// 0-edge bipartite relation with NULL segments
			RelationSnapshot emptyRel = new RelationSnapshot(buildArena, 3, 0, OffHeapSlice.NULL, OffHeapSlice.NULL,
					OffHeapSlice.NULL, OffHeapSlice.NULL, List.of(), List.of(), (byte) 2, (byte) 4, (byte) 4);
			emptyRel.setTargetNodeCount(5);

			Map<String, RelationSnapshot> rels = new LinkedHashMap<>();
			rels.put("bought", bought);
			rels.put("empty_rel", emptyRel);
			GraphSnapshot graph = new GraphSnapshot(buildArena, rels);

			bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x0B, 3L)
					.withDomainDenseIdWidth(0, (byte) 2)
					.withDomainKeyAttribute(0, "user_id", (byte) 0x0B, List.of("alice", "bob", "carol"))
					.withDomain(1, "Item", (byte) 0x04, 5L).withDomainDenseIdWidth(1, (byte) 4)
					.withDomainKeyAttribute(1, "item_id", (byte) 0x04, List.of("10", "20", "30", "40", "50"))
					.withRelationDomain("bought", 0, 1).withRelationDomain("empty_rel", 0, 1).withCsc(true)
					.withCoo(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, graph, Map.of(), Map.of(), Map.of(), Map.of()));
		}

		try (OffHeapArena loadArena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(bytes, loadArena, true);
			assertEquals((short) 11, loaded.version());

			// denseIdWidth preserved across withDomainKeyAttribute + build
			DomainMeta userMeta = loaded.graph().getDomainMeta("User");
			DomainMeta itemMeta = loaded.graph().getDomainMeta("Item");
			assertNotNull(userMeta);
			assertNotNull(itemMeta);
			assertEquals((byte) 2, userMeta.denseIdWidth(), "User denseIdWidth=2 must survive withDomainKeyAttribute");
			assertEquals((byte) 4, itemMeta.denseIdWidth());
			assertEquals("bob", loaded.getDomain("User").resolveKey(1));
			assertEquals(2L, loaded.getDomain("User").resolveDenseId("carol"));

			RelationSnapshot bought = loaded.graph().getRelationSnapshot("bought");
			assertNotNull(bought);
			assertEquals((byte) 2, bought.getSrcNodeIdWidth());
			assertEquals((byte) 4, bought.getNodeIdWidth());
			assertEquals(3, bought.getNodeCount());
			assertEquals(5, bought.getTargetNodeCount());
			assertTrue(bought.hasCsc());
			assertTrue(bought.hasCoo());

			// CSC across all 5 target nodes (including target node 4 > srcNodeCount 3)
			assertArrayEquals(new int[]{2}, bought.getInTargets(0));
			assertArrayEquals(new int[0], bought.getInTargets(1));
			assertArrayEquals(new int[]{0}, bought.getInTargets(2));
			assertArrayEquals(new int[0], bought.getInTargets(3));
			assertArrayEquals(new int[]{0, 1}, bought.getInTargets(4));

			// O(1) off-heap readCscEdgeId maps CSC slots directly to CSR edge attributes
			OffHeapSlice priceAttr = bought.getAttributeSegments().get(0);
			assertEquals(3L, bought.readCscEdgeId(0)); // v=0 <- u=2 (e=3, price=40.5)
			assertEquals(40.5f, priceAttr.getFloatAtIndexLE(bought.readCscEdgeId(0)));
			assertEquals(0L, bought.readCscEdgeId(1)); // v=2 <- u=0 (e=0, price=10.5)
			assertEquals(10.5f, priceAttr.getFloatAtIndexLE(bought.readCscEdgeId(1)));
			assertEquals(1L, bought.readCscEdgeId(2)); // v=4 <- u=0 (e=1, price=20.5)
			assertEquals(2L, bought.readCscEdgeId(3)); // v=4 <- u=1 (e=2, price=30.5)

			// Dedicated v0.11 COO arrays strictly little-endian with mixed widths (srcW=2,
			// tgtW=4)
			OffHeapSlice cooSrc = bought.getCooSrcSegment();
			OffHeapSlice cooTgt = bought.getCooTgtSegment();
			OffHeapSlice cooEid = bought.getCooEdgeIdsSegment();
			assertFalse(cooSrc.isNull());
			assertFalse(cooTgt.isNull());
			assertFalse(cooEid.isNull());
			int[] expectedSrc = {0, 0, 1, 2};
			int[] expectedTgt = {2, 4, 4, 0};
			for (int e = 0; e < 4; e++) {
				assertEquals(expectedSrc[e], Short.toUnsignedInt(cooSrc.getShortAtIndexLE(e)));
				assertEquals(expectedTgt[e], cooTgt.getIntAtIndexLE(e));
				assertEquals(e, cooEid.getIntAtIndexLE(e));
			}

			// 0-edge relation loads cleanly with valid (tgtN+1) CSC offsets and NULL col
			RelationSnapshot empty = loaded.graph().getRelationSnapshot("empty_rel");
			assertNotNull(empty);
			assertEquals(0L, empty.getEdgeCount());
			assertEquals(5, empty.getTargetNodeCount());
			assertEquals(0, empty.getInDegree(4));
		}
	}

	// =========================================================================
	// HIGH-13: Raw COO uses srcWidth (not tgtWidth) & v0.9 0x04 is NOT virtual
	// =========================================================================

	@Test
	@DisplayName("HIGH-13: Raw COO (encodingId=6) sizes/reads sources with srcWidth and v0.9 secFeatures=0x04 still audits CSR")
	void testRawCooUsesSrcWidthAndV09RawUint16NotVirtual() {
		// 1. Mixed-width bipartite Raw COO (encodingId=6): srcW=2 (User[3]), tgtW=4
		// (Item[5]), 4 edges
		byte[] baseV11;
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			OffHeapSlice cooSrc16 = arena.allocate(4L * 2L, 2L);
			cooSrc16.setShortAtIndexLE(0, (short) 0);
			cooSrc16.setShortAtIndexLE(1, (short) 1);
			cooSrc16.setShortAtIndexLE(2, (short) 2);
			cooSrc16.setShortAtIndexLE(3, (short) 0);

			OffHeapSlice cooTgt32 = arena.allocate(4L * 4L, 4L);
			cooTgt32.copyFromIntArrayLE(new int[]{0, 2, 4, 3}, 0, 0L, 4);

			RelationSnapshot rel = new RelationSnapshot(arena, 3, 4, cooSrc16, cooTgt32, OffHeapSlice.NULL,
					OffHeapSlice.NULL, List.of(), List.of(), (byte) 2, (byte) 4, (byte) 4);
			rel.setTargetNodeCount(5);
			GraphSnapshot g = new GraphSnapshot(arena, Map.of("coo_rel", rel));
			baseV11 = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x03, 3L)
					.withDomainDenseIdWidth(0, (byte) 2).withDomain(1, "Item", (byte) 0x03, 5L)
					.withDomainDenseIdWidth(1, (byte) 4).withRelationDomain("coo_rel", 0, 1).withCsc(false)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, g, Map.of(), Map.of(), Map.of(), Map.of()));
		}

		long relStart = locateRelCatalogStart(baseV11);
		ByteBuffer bb = ByteBuffer.wrap(baseV11).order(ByteOrder.LITTLE_ENDIAN);
		bb.put((int) relStart + ImpulseLayoutsV0_11.REL_OFF_ENCODING_ID, (byte) 6); // encodingId = 6 (RAW COO)
		bb.putLong((int) relStart + ImpulseLayoutsV0_11.REL_OFF_CSR_ROW_OFF_BYTES, 8L); // 4 edges * 2B srcWidth = 8B

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// Valid 16-bit source IDs {0, 1, 2, 0} < 3 must succeed
			BinarySnapshotLoader.LoadedSnapshot ok = BinarySnapshotLoader.loadSnapshot(baseV11, arena, false);
			assertNotNull(ok);

			// Out-of-bounds 16-bit source ID = 3 (>= User.nodeCount 3) must fail
			byte[] badSrc = baseV11.clone();
			long csrRowOff = ByteBuffer.wrap(badSrc).order(ByteOrder.LITTLE_ENDIAN)
					.getLong((int) relStart + ImpulseLayoutsV0_11.REL_OFF_CSR_ROW_OFF_OFFSET);
			ByteBuffer.wrap(badSrc).order(ByteOrder.LITTLE_ENDIAN).putShort((int) csrRowOff + 2, (short) 3);
			assertThrows(IllegalArgumentException.class, () -> BinarySnapshotLoader.loadSnapshot(badSrc, arena, false));
		}

		// 2. v0.9 relation with secFeatures=0x04 (SECTION_FEAT_RAW_UINT16) must NOT
		// skip CSR audit
		byte[] v09 = buildBasicSnapshot((short) 9);
		long v09RelStart = locateRelCatalogStart(v09);
		ByteBuffer v09Bb = ByteBuffer.wrap(v09).order(ByteOrder.LITTLE_ENDIAN);
		long v09CsrRowOff = v09Bb.getLong((int) v09RelStart + 40);
		v09Bb.putLong((int) v09RelStart + 32, 0x04L); // bit 2 = RAW_UINT16 in v0.9
		v09Bb.putInt((int) v09CsrRowOff, 99); // corrupt rowOffsets[0] != 0
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			assertThrows(IllegalArgumentException.class, () -> BinarySnapshotLoader.loadSnapshot(v09, arena, false),
					"v0.9 secFeatures=0x04 must not bypass CSR validation");
		}
	}

	// =========================================================================
	// HIGH-14: SnapshotSwapManager.Holder.release() never underflows to -1
	// =========================================================================

	@Test
	@DisplayName("HIGH-14: SnapshotSwapManager.Holder.release() clamps at 0 on double-release")
	void testSnapshotSwapManagerDoubleReleaseNoUnderflow() {
		AtomicBoolean closed = new AtomicBoolean(false);
		AutoCloseable res1 = () -> closed.set(true);
		AutoCloseable res2 = () -> {
		};
		SnapshotSwapManager<AutoCloseable> mgr = new SnapshotSwapManager<>(res1);

		SnapshotSwapManager.Holder<AutoCloseable> h = mgr.acquireCurrent();
		assertEquals(1, h.getActiveReaders());
		h.release();
		assertEquals(0, h.getActiveReaders());
		assertThrows(IllegalStateException.class, h::release);
		assertEquals(0, h.getActiveReaders(), "activeReaders must remain 0, never underflow to -1");

		// A fresh reader retains to 1; swap must NOT close res1 while reader holds it
		SnapshotSwapManager.Holder<AutoCloseable> live = mgr.acquireCurrent();
		assertEquals(1, live.getActiveReaders());
		mgr.swap(res2);
		assertFalse(closed.get(), "Retired snapshot must stay open while active reader holds lease");
		live.release();
		assertTrue(closed.get(), "Retired snapshot must close once active reader releases");
		mgr.close();
	}

	// =========================================================================
	// HIGH-22: LoadedDomain.resolveDenseId() Section 4 MPHF, Permutation, &
	// zero-String-alloc off-heap scan
	// =========================================================================

	@Test
	@DisplayName("HIGH-22: LoadedDomain.resolveDenseId queries Section 4 MPHF (0x04), Permutation (0x01), and off-heap scan")
	void testLoadedDomainResolveDenseIdMphfPermutationAndOffHeapScan() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// Keys: 0="charlie", 1="alpha", 2="bravo", 3="café"
			String[] keys = {"charlie", "alpha", "bravo", "café"};
			ByteArrayOutputStream strData = new ByteArrayOutputStream();
			int[] strOffs = new int[keys.length + 1];
			for (int i = 0; i < keys.length; i++) {
				byte[] utf8 = keys[i].getBytes(StandardCharsets.UTF_8);
				strData.writeBytes(utf8);
				strOffs[i + 1] = strData.size();
			}
			byte[] dataArr = strData.toByteArray();
			OffHeapSlice dataSeg = arena.allocate(dataArr.length, 1);
			dataSeg.copyFromByteArray(dataArr, 0, 0L, dataArr.length);
			OffHeapSlice offsSeg = arena.allocate((long) strOffs.length * 4L, 4);
			offsSeg.copyFromIntArrayLE(strOffs, 0, 0L, strOffs.length);

			BinarySnapshotLoader.LoadedAttribute keyAttr = new BinarySnapshotLoader.LoadedAttribute("k", (byte) 0x0B, 1,
					0, 0, 0, dataArr.length, 0, (long) strOffs.length * 4L);

			// 1. Build Section 4 MPHF (0x04) matching C++ impulse_index.cpp FNV-1a layout
			long keyCount = keys.length;
			long seed = 0x123456789ABCDEF0L;
			ByteArrayOutputStream pool = new ByteArrayOutputStream();
			pool.write(0); // byte 0 is empty sentinel
			int[] poolOffs = new int[keys.length];
			for (int i = 0; i < keys.length; i++) {
				poolOffs[i] = pool.size();
				pool.writeBytes(keys[i].getBytes(StandardCharsets.UTF_8));
				pool.write(0);
			}
			byte[] poolBytes = pool.toByteArray();
			int[] slotStrOff = new int[(int) keyCount];
			int[] slotDenseId = new int[(int) keyCount];
			for (int i = 0; i < keys.length; i++) {
				long h = 0xcbf29ce484222325L ^ seed;
				for (byte b : keys[i].getBytes(StandardCharsets.UTF_8)) {
					h ^= (b & 0xFFL);
					h *= 0x100000001b3L;
				}
				int slot = (int) Long.remainderUnsigned(h, keyCount);
				while (slotStrOff[slot] != 0) {
					slot = (slot + 1) % (int) keyCount;
				}
				slotStrOff[slot] = poolOffs[i];
				slotDenseId[slot] = i;
			}
			long mphfBytes = 32L + poolBytes.length + keyCount * 8L;
			OffHeapSlice mphfSeg = arena.allocate(mphfBytes, 8L);
			mphfSeg.setLongLE(0L, keyCount);
			mphfSeg.setLongLE(8L, seed);
			mphfSeg.setIntLE(16L, poolBytes.length);
			mphfSeg.copyFromByteArray(poolBytes, 0, 32L, poolBytes.length);
			long tblOff = 32L + poolBytes.length;
			for (int s = 0; s < keyCount; s++) {
				mphfSeg.setIntLE(tblOff + s * 8L, slotStrOff[s]);
				mphfSeg.setIntLE(tblOff + s * 8L + 4L, slotDenseId[s]);
			}

			// Attach MPHF to a domain whose dataSeg is NULL to prove O(1) MPHF path is
			// actually taken!
			BinarySnapshotLoader.LoadedDomain mphfDom = new BinarySnapshotLoader.LoadedDomain(0, "MphfDom", (byte) 0x0B,
					(byte) 4, 4L, 0, List.of(keyAttr), List.of(OffHeapSlice.NULL), List.of(OffHeapSlice.NULL),
					List.of(OffHeapSlice.NULL));
			mphfDom.attachKeyIndex(new BinarySnapshotLoader.LoadedIndex(0, 0, 0xFFFF, 0, (byte) 0x04, "mphf", 4096L,
					mphfBytes, 0L, mphfSeg));
			assertEquals(0L, mphfDom.resolveDenseId("charlie"));
			assertEquals(1L, mphfDom.resolveDenseId("alpha"));
			assertEquals(2L, mphfDom.resolveDenseId("bravo"));
			assertEquals(3L, mphfDom.resolveDenseId("café"));
			assertEquals(-1L, mphfDom.resolveDenseId("missing"));
			assertEquals(-1L, mphfDom.resolveDenseId("bad\0nul"));

			// 2. Section 4 Permutation (0x01): sorted order is "alpha"(1), "bravo"(2),
			// "café"(3), "charlie"(0)
			// 2a. 16B-headered layout
			OffHeapSlice permHeadered = arena.allocate(128L, 8L);
			permHeadered.setLongLE(0L, 4L);
			permHeadered.setLongLE(8L, 0L);
			permHeadered.setIntLE(16L, 1);
			permHeadered.setIntLE(20L, 2);
			permHeadered.setIntLE(24L, 3);
			permHeadered.setIntLE(28L, 0);
			BinarySnapshotLoader.LoadedDomain permDom1 = new BinarySnapshotLoader.LoadedDomain(0, "Perm1", (byte) 0x0B,
					(byte) 4, 4L, 0, List.of(keyAttr), List.of(dataSeg), List.of(OffHeapSlice.NULL), List.of(offsSeg));
			permDom1.attachKeyIndex(new BinarySnapshotLoader.LoadedIndex(0, 0, 0xFFFF, 0, (byte) 0x01, "perm1", 4096L,
					128L, 0L, permHeadered));
			assertEquals(1L, permDom1.resolveDenseId("alpha"));
			assertEquals(2L, permDom1.resolveDenseId("bravo"));
			assertEquals(3L, permDom1.resolveDenseId("café"));
			assertEquals(0L, permDom1.resolveDenseId("charlie"));
			assertEquals(-1L, permDom1.resolveDenseId("delta"));

			// 2b. 128B-padded raw u32[] layout (no 16B header)
			OffHeapSlice permRawPadded = arena.allocate(128L, 8L);
			permRawPadded.setIntAtIndexLE(0, 1);
			permRawPadded.setIntAtIndexLE(1, 2);
			permRawPadded.setIntAtIndexLE(2, 3);
			permRawPadded.setIntAtIndexLE(3, 0);
			BinarySnapshotLoader.LoadedDomain permDom2 = new BinarySnapshotLoader.LoadedDomain(0, "Perm2", (byte) 0x0B,
					(byte) 4, 4L, 0, List.of(keyAttr), List.of(dataSeg), List.of(OffHeapSlice.NULL), List.of(offsSeg));
			permDom2.attachKeyIndex(new BinarySnapshotLoader.LoadedIndex(0, 0, 0xFFFF, 0, (byte) 0x01, "perm2", 4096L,
					128L, 0L, permRawPadded));
			assertEquals(1L, permDom2.resolveDenseId("alpha"));
			assertEquals(3L, permDom2.resolveDenseId("café"));
			assertEquals(0L, permDom2.resolveDenseId("charlie"));
			assertEquals(-1L, permDom2.resolveDenseId("zzz"));

			// 3. Zero-String-alloc off-heap UUID128 & UINT64 fallback scan
			UUID u0 = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
			OffHeapSlice uuidSeg = arena.allocate(16L, 8L);
			uuidSeg.setLongBE(0L, u0.getMostSignificantBits());
			uuidSeg.setLongBE(8L, u0.getLeastSignificantBits());
			BinarySnapshotLoader.LoadedAttribute uuidAttr = new BinarySnapshotLoader.LoadedAttribute("uid", (byte) 0x0C,
					1, 0, 0, 0, 16L, 0, 0);
			BinarySnapshotLoader.LoadedDomain uuidDom = new BinarySnapshotLoader.LoadedDomain(0, "UuidDom", (byte) 0x0C,
					(byte) 4, 1L, 0, List.of(uuidAttr), List.of(uuidSeg), List.of(OffHeapSlice.NULL),
					List.of(OffHeapSlice.NULL));
			assertEquals(0L, uuidDom.resolveDenseId(u0.toString()));
			assertEquals(-1L, uuidDom.resolveDenseId("not-a-uuid"));
		}
	}

	// =========================================================================
	// MED-01 & MED-02: Strict v0.10+ widths & raw encodings 0x02 / 0x07
	// =========================================================================

	@Test
	@DisplayName("MED-01 & MED-02: v0.11 rejects width=0/2 edgeIndexWidth and accepts raw encodings 0x02 (UINT16) and 0x07 (UINT64)")
	void testStrictWidthsAndRawEncodings02And07() {
		byte[] baseV11 = buildBasicSnapshot((short) 11);
		long relStart = locateRelCatalogStart(baseV11);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// MED-01: v0.11 rejects nodeIdWidth=0, edgeIndexWidth=0, edgeIndexWidth=2
			for (byte badW : new byte[]{0, 3}) {
				byte[] m = baseV11.clone();
				m[(int) relStart + ImpulseLayoutsV0_11.REL_OFF_NODE_ID_WIDTH] = badW;
				assertThrows(IllegalArgumentException.class, () -> BinarySnapshotLoader.loadSnapshot(m, arena, false));
			}
			for (byte badEW : new byte[]{0, 2}) {
				byte[] m = baseV11.clone();
				m[(int) relStart + ImpulseLayoutsV0_11.REL_OFF_EDGE_INDEX_WIDTH] = badEW;
				assertThrows(IllegalArgumentException.class, () -> BinarySnapshotLoader.loadSnapshot(m, arena, false));
			}

			// MED-02: encodingId = 0x02 (RAW_UINT16) with 2B targets
			byte[] enc02Bytes;
			try (OffHeapArena bArena = OffHeapArena.ofConfined()) {
				OffHeapSlice rowOff = bArena.allocate(16L, 4L);
				rowOff.copyFromIntArrayLE(new int[]{0, 1, 2, 2}, 0, 0L, 4);
				OffHeapSlice col16 = bArena.allocate(4L, 2L);
				col16.setShortAtIndexLE(0, (short) 1);
				col16.setShortAtIndexLE(1, (short) 2);
				RelationSnapshot r = new RelationSnapshot(bArena, 3, 2, rowOff, col16, OffHeapSlice.NULL,
						OffHeapSlice.NULL, List.of(), List.of(), (byte) 2, (byte) 2, (byte) 4);
				GraphSnapshot g = new GraphSnapshot(bArena, Map.of("r16", r));
				enc02Bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "D", (byte) 0x03, 3L)
						.withDomainDenseIdWidth(0, (byte) 2).withRelationDomain("r16", 0, 0).withCsc(false)
						.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
								(short) 11, g, Map.of(), Map.of(), Map.of(), Map.of()));
			}
			long r16Start = locateRelCatalogStart(enc02Bytes);
			enc02Bytes[(int) r16Start + ImpulseLayoutsV0_11.REL_OFF_ENCODING_ID] = 0x02;
			BinarySnapshotLoader.LoadedSnapshot loaded02 = BinarySnapshotLoader.loadSnapshot(enc02Bytes, arena, false);
			assertArrayEquals(new int[]{1}, loaded02.graph().getRelationSnapshot("r16").getTargets(0));

			// MED-02: encodingId = 0x07 (RAW_UINT64) with 8B targets
			byte[] enc07Bytes;
			try (OffHeapArena bArena = OffHeapArena.ofConfined()) {
				OffHeapSlice rowOff = bArena.allocate(32L, 8L);
				rowOff.setLongAtIndexLE(0, 0L);
				rowOff.setLongAtIndexLE(1, 1L);
				rowOff.setLongAtIndexLE(2, 2L);
				rowOff.setLongAtIndexLE(3, 2L);
				OffHeapSlice col64 = bArena.allocate(16L, 8L);
				col64.setLongAtIndexLE(0, 1L);
				col64.setLongAtIndexLE(1, 2L);
				RelationSnapshot r = new RelationSnapshot(bArena, 3, 2, rowOff, col64, OffHeapSlice.NULL,
						OffHeapSlice.NULL, List.of(), List.of(), (byte) 8, (byte) 8, (byte) 8);
				GraphSnapshot g = new GraphSnapshot(bArena, Map.of("r64", r));
				enc07Bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "D", (byte) 0x03, 3L)
						.withDomainDenseIdWidth(0, (byte) 8).withRelationDomain("r64", 0, 0).withCsc(false)
						.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
								(short) 11, g, Map.of(), Map.of(), Map.of(), Map.of()));
			}
			long r64Start = locateRelCatalogStart(enc07Bytes);
			enc07Bytes[(int) r64Start + ImpulseLayoutsV0_11.REL_OFF_ENCODING_ID] = 0x07;
			BinarySnapshotLoader.LoadedSnapshot loaded07 = BinarySnapshotLoader.loadSnapshot(enc07Bytes, arena, false);
			assertArrayEquals(new int[]{2}, loaded07.graph().getRelationSnapshot("r64").getTargets(1));
		}
	}

	// =========================================================================
	// MED-03: 64-bit unmaterialized domain/relation preserves exact long count
	// (no clamping to Integer.MAX_VALUE) and rejects materialized COO
	// =========================================================================

	@Test
	@DisplayName("MED-03: 64-bit unmaterialized 5B-node relation preserves exact long count, fails fast on int getNodeCount(), rejects COO")
	void testSixtyFourBitUnmaterializedAndCooCheck() {
		long fiveBillion = 5_000_000_000L;
		byte[] base;
		try (OffHeapArena bArena = OffHeapArena.ofConfined()) {
			RelationSnapshot r = new RelationSnapshot(bArena, 0, 0, OffHeapSlice.NULL, OffHeapSlice.NULL,
					OffHeapSlice.NULL, OffHeapSlice.NULL, List.of(), List.of(), (byte) 8, (byte) 8, (byte) 8);
			GraphSnapshot g = new GraphSnapshot(bArena, Map.of("huge", r));
			base = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Hyperscale", (byte) 0x14, 0L)
					.withDomainDenseIdWidth(0, (byte) 8).withRelationDomain("huge", 0, 0).withCsc(false).withCoo(false)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, g, Map.of(), Map.of(), Map.of(), Map.of()));
		}

		// Patch domain nodeCount & relation nodeCount to 5B with all section offsets =
		// 0
		ByteBuffer bb = ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN);
		long fdo = bb.getLong(30);
		long dirOff = fdo > 0 ? fdo : Integer.toUnsignedLong(bb.getInt(6));
		int strBytes = bb.getInt((int) dirOff);
		long domStart = dirOff + ((4L + strBytes + 127L) & ~127L);
		long relStart = locateRelCatalogStart(base);
		bb.putLong((int) domStart + 8, fiveBillion);
		bb.putLong((int) relStart + ImpulseLayoutsV0_11.REL_OFF_NODE_COUNT, fiveBillion);
		recomputeHeaderCrc(base);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(base, arena, false);
			RelationSnapshot huge = loaded.graph().getRelationSnapshot("huge");
			assertNotNull(huge);
			assertEquals(fiveBillion, huge.getNodeCountLong(), "Must preserve exact 64-bit nodeCount without clamping");
			assertEquals(fiveBillion, huge.getTargetNodeCountLong());
			assertThrows(ArithmeticException.class, huge::getNodeCount,
					"32-bit int getNodeCount() must fail fast instead of returning clamped Integer.MAX_VALUE");

			// Patching non-zero cooSrcOffset on a 64-bit > Integer.MAX_VALUE relation must
			// fail fast (not treated as unmaterialized)
			byte[] withCoo = base.clone();
			ByteBuffer.wrap(withCoo).order(ByteOrder.LITTLE_ENDIAN)
					.putLong((int) (relStart + ImpulseLayoutsV0_11.REL_OFF_COO_SRC_OFFSET), 4096L);
			ByteBuffer.wrap(withCoo).order(ByteOrder.LITTLE_ENDIAN)
					.putLong((int) (relStart + ImpulseLayoutsV0_11.REL_OFF_COO_SRC_BYTES), 128L);
			assertThrows(IllegalArgumentException.class,
					() -> BinarySnapshotLoader.loadSnapshot(withCoo, arena, false));
		}
	}

	// =========================================================================
	// HIGH-02 (Bipartite RelationStatisticsCalculator), LOW-01 (idempotent close),
	// LOW-02 (empty target domain padded CSC offsets)
	// =========================================================================

	@Test
	@DisplayName("HIGH-02 + LOW-01 + LOW-02: Bipartite mixed-width RelationStatisticsCalculator, idempotent RelationSnapshot.close, empty target domain CSC")
	void testBipartiteStatsIdempotentCloseAndEmptyTargetCsc() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// Bipartite: 2 src nodes -> 5 tgt nodes (tgtN > srcN), 16-bit target IDs,
			// 64-bit edge indices
			OffHeapSlice rowOff = arena.allocate(3L * 8L, 8L);
			rowOff.setLongAtIndexLE(0, 0L);
			rowOff.setLongAtIndexLE(1, 2L);
			rowOff.setLongAtIndexLE(2, 4L);
			OffHeapSlice colTgt = arena.allocate(4L * 2L, 2L);
			colTgt.setShortAtIndexLE(0, (short) 4);
			colTgt.setShortAtIndexLE(1, (short) 4);
			colTgt.setShortAtIndexLE(2, (short) 3);
			colTgt.setShortAtIndexLE(3, (short) 4);

			RelationSnapshot bipartite = new RelationSnapshot(arena, 2, 4, rowOff, colTgt, OffHeapSlice.NULL,
					OffHeapSlice.NULL, List.of(), List.of(), (byte) 2, (byte) 2, (byte) 8);
			bipartite.setTargetNodeCount(5);

			RelationStatistics stats = RelationStatisticsCalculator.calculate(bipartite);
			assertEquals(2, stats.getNodeCount());
			assertEquals(4, stats.getEdgeCount());
			assertEquals(3, stats.getMaxInDegree(), "Target node 4 has in-degree 3");
			assertEquals(4.0 / 5.0, stats.getAvgInDegree(), 1e-6);

			// LOW-01: idempotent close on owning arena
			OffHeapArena owned = OffHeapArena.ofConfined();
			RelationSnapshot ownedRel = new RelationSnapshot(owned, 1, 0, OffHeapSlice.NULL, OffHeapSlice.NULL);
			ownedRel.close();
			assertFalse(owned.isAlive());
			assertDoesNotThrow(ownedRel::close);

			// LOW-02: empty target domain (tgtN=0, edgeCount=0) with 128B-padded CSC
			// offsets
			byte[] emptyTgtBytes;
			try (OffHeapArena bArena = OffHeapArena.ofConfined()) {
				RelationSnapshot r = new RelationSnapshot(bArena, 2, 0, OffHeapSlice.NULL, OffHeapSlice.NULL);
				r.setTargetNodeCount(0);
				GraphSnapshot g = new GraphSnapshot(bArena, Map.of("to_empty", r));
				emptyTgtBytes = new DefaultSnapshotBuilder().withVersion((short) 11)
						.withDomain(0, "Src", (byte) 0x03, 2L).withDomain(1, "EmptyTgt", (byte) 0x03, 0L)
						.withRelationDomain("to_empty", 0, 1).withCsc(true)
						.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
								(short) 11, g, Map.of(), Map.of(), Map.of(), Map.of()));
			}
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(emptyTgtBytes, arena, true);
			RelationSnapshot loadedEmpty = loaded.graph().getRelationSnapshot("to_empty");
			assertNotNull(loadedEmpty);
			assertEquals(0, loadedEmpty.getTargetNodeCount());
			assertEquals(0L, loadedEmpty.getEdgeCount());
		}
	}
}
