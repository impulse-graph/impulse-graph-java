package org.impulsegraph.api.memory;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class OffHeapMemoryTest {

	@Test
	void testLittleEndianAndBigEndianAccessors() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			assertTrue(arena.isAlive());
			OffHeapSlice s = arena.allocate(64, 8);
			assertFalse(s.isNull());
			assertEquals(64L, s.byteSize());

			s.setShortLE(0, (short) 0x1234);
			assertEquals((byte) 0x34, s.getByte(0));
			assertEquals((byte) 0x12, s.getByte(1));
			assertEquals((short) 0x1234, s.getShortLE(0));

			s.setIntLE(4, 0x01020304);
			assertEquals((byte) 0x04, s.getByte(4));
			assertEquals((byte) 0x01, s.getByte(7));
			assertEquals(0x01020304, s.getIntLE(4));
			assertEquals(0x01020304, s.getIntAtIndexLE(1));

			s.setLongLE(8, 0x0102030405060708L);
			assertEquals(0x0102030405060708L, s.getLongLE(8));
			assertEquals(0x0102030405060708L, s.getLongAtIndexLE(1));

			s.setLongBE(16, 0x0102030405060708L);
			assertEquals((byte) 0x01, s.getByte(16));
			assertEquals((byte) 0x08, s.getByte(23));
			assertEquals(0x0102030405060708L, s.getLongBE(16));

			s.setFloatLE(24, 3.5f);
			assertEquals(3.5f, s.getFloatLE(24));

			s.setDoubleLE(32, -42.25);
			assertEquals(-42.25, s.getDoubleLE(32));
			assertEquals(-42.25, s.getDoubleAtIndexLE(4));

			// Unsigned width readers
			s.setShortLE(40, (short) 0xFFFF);
			assertEquals(65535L, s.slice(40, 2).readUnsignedWidthLE(0, 2));
			s.setIntLE(44, 0x80000001);
			assertEquals(0x80000001L, s.slice(44, 4).readUnsignedWidthLE(0, 4));
		}
	}

	@Test
	void testIdempotentCloseAndNullSlice() {
		assertTrue(OffHeapSlice.NULL.isNull());
		assertEquals(0L, OffHeapSlice.NULL.byteSize());
		assertSame(OffHeapSlice.NULL, OffHeapSlice.of(null));

		OffHeapArena arena = OffHeapArena.ofShared();
		assertTrue(arena.isAlive());
		arena.close();
		assertFalse(arena.isAlive());
		assertDoesNotThrow(arena::close);
	}
}
