package org.impulsegraph.api.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicReference;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Seam 1 OffHeapSlice / OffHeapArena / OffHeapBitSet Hardening Tests")
class OffHeapSeam1Test {

	@Test
	@DisplayName("CRIT-06: Empty heap array slice is NOT classified as OffHeapSlice.NULL")
	void testEmptyHeapArrayNotNull() {
		assertThat(OffHeapSlice.NULL.isNull()).isTrue();
		assertThat(OffHeapSlice.of(null).isNull()).isTrue();

		OffHeapSlice emptyBytes = OffHeapSlice.ofArray(new byte[0]);
		OffHeapSlice emptyLongs = OffHeapSlice.ofArray(new long[0]);
		assertThat(emptyBytes.isNull()).isFalse();
		assertThat(emptyBytes.byteSize()).isEqualTo(0L);
		assertThat(emptyLongs.isNull()).isFalse();
		assertThat(OffHeapSlice.of(emptyLongs.segment()).isNull()).isFalse();
	}

	@Test
	@DisplayName("CRIT-06: Indexed accessors reject overflow indices via checked getAtIndex/setAtIndex")
	void testIndexedAccessOverflowChecked() {
		OffHeapSlice slice = OffHeapSlice.ofArray(new long[4]);
		slice.setLongAtIndexLE(2, 0x1122334455667788L);
		assertThat(slice.getLongAtIndexLE(2)).isEqualTo(0x1122334455667788L);

		// 1L << 61 would wrap (index << 3) == 0 if unchecked
		assertThatThrownBy(() -> slice.getLongAtIndexLE(1L << 61)).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> slice.setLongAtIndexLE(1L << 61, 1L)).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> slice.getIntAtIndexLE(1L << 62)).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> slice.readUnsignedWidthLE(1L << 62, 4)).isInstanceOf(IndexOutOfBoundsException.class);
	}

	@Test
	@DisplayName("HIGH-03: Confined OffHeapArena close from wrong thread does not leak native memory")
	void testConfinedArenaWrongThreadCloseRecovery() throws InterruptedException {
		OffHeapArena confined = OffHeapArena.ofConfined();
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		Thread other = new Thread(() -> {
			try {
				confined.close();
			} catch (Throwable t) {
				thrown.set(t);
			}
		});
		other.start();
		other.join();

		assertThat(thrown.get()).isInstanceOf(WrongThreadException.class);
		assertThat(confined.isAlive()).isTrue();

		// Owner thread must still be able to close cleanly
		confined.close();
		assertThat(confined.isAlive()).isFalse();
		// Second close is idempotent
		confined.close();
	}

	@Test
	@DisplayName("HIGH-43: OffHeapBitSet masks tail bits, defaults 2-arg ctor to isZeroed=false, fast heapCopy")
	void testOffHeapBitSetTailMaskAndHeapCopy() {
		long[] raw = new long[]{-1L, -1L};
		OffHeapSlice slice = OffHeapSlice.ofArray(raw);
		// bitCount = 70 -> word 0 has 64 bits, word 1 has only 6 valid bits (bits
		// 64..69)
		OffHeapBitSet bs = new OffHeapBitSet(slice, 70);
		assertThat(bs.cardinality()).isEqualTo(70L);
		assertThat(bs.get(69)).isTrue();
		assertThat(bs.get(70)).isFalse();
		assertThat(bs.nextSetBit(70)).isEqualTo(-1);

		OffHeapBitSet copy = OffHeapBitSet.heapCopy(bs);
		assertThat(copy.bitCount()).isEqualTo(70);
		assertThat(copy.cardinality()).isEqualTo(70L);
		assertThat(copy.get(69)).isTrue();
		assertThat(copy.get(70)).isFalse();
	}
}
