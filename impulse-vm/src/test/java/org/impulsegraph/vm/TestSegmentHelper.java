package org.impulsegraph.vm;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

/**
 * Utility helper for allocating test OffHeapSlices portably across Java 21 and
 * 22+.
 */
public final class TestSegmentHelper {

	private TestSegmentHelper() {
	}

	public static OffHeapSlice allocateInts(OffHeapArena arena, int... values) {
		OffHeapSlice seg = arena.allocate((long) values.length * 4L, 4L);
		seg.copyFromIntArrayLE(values, 0, 0L, values.length);
		return seg;
	}
}
