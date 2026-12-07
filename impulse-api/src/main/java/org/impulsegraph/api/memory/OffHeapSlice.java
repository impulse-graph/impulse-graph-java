package org.impulsegraph.api.memory;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Zero-overhead, strictly little-endian off-heap memory slice facade isolating
 * {@code java.lang.foreign.MemorySegment} for Multi-Release JAR (JDK 21 LTS +
 * JDK 22+/25 LTS) compatibility.
 *
 * <p>
 * This class is {@code final} with a {@code final} backing segment so HotSpot
 * C2 inlines every accessor monomorphically to a single load/store instruction.
 * Callers that do not invoke {@link #segment()} compile to standard Java 21
 * bytecode ({@code 65.0}) with zero preview classfile markers.
 */
public final class OffHeapSlice {

	public static final OffHeapSlice NULL = new OffHeapSlice(MemorySegment.NULL);

	private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED
			.withOrder(ByteOrder.LITTLE_ENDIAN);
	private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
	private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED
			.withOrder(ByteOrder.LITTLE_ENDIAN);
	private static final ValueLayout.OfLong LONG_BE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
	private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED
			.withOrder(ByteOrder.LITTLE_ENDIAN);
	private static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE_UNALIGNED
			.withOrder(ByteOrder.LITTLE_ENDIAN);

	private final MemorySegment segment;

	private OffHeapSlice(MemorySegment segment) {
		this.segment = segment;
	}

	public static OffHeapSlice of(MemorySegment segment) {
		if (segment == null || (segment.isNative() && segment.address() == 0L && segment.byteSize() == 0L)) {
			return NULL;
		}
		return new OffHeapSlice(segment);
	}

	public static OffHeapSlice ofArray(byte[] array) {
		return new OffHeapSlice(MemorySegment.ofArray(array));
	}

	public static OffHeapSlice ofArray(short[] array) {
		return new OffHeapSlice(MemorySegment.ofArray(array));
	}

	public static OffHeapSlice ofArray(int[] array) {
		return new OffHeapSlice(MemorySegment.ofArray(array));
	}

	public static OffHeapSlice ofArray(long[] array) {
		return new OffHeapSlice(MemorySegment.ofArray(array));
	}

	public static OffHeapSlice ofArray(float[] array) {
		return new OffHeapSlice(MemorySegment.ofArray(array));
	}

	public static OffHeapSlice ofArray(double[] array) {
		return new OffHeapSlice(MemorySegment.ofArray(array));
	}

	public static OffHeapSlice ofBuffer(ByteBuffer buffer) {
		return new OffHeapSlice(MemorySegment.ofBuffer(buffer));
	}

	/**
	 * Raw FFM escape hatch intended strictly for SIMD vector backends and native
	 * interop. Callers outside versioned classes should prefer the typed accessors
	 * on {@code OffHeapSlice}.
	 */
	public MemorySegment segment() {
		return segment;
	}

	public long byteSize() {
		return segment.byteSize();
	}

	public long address() {
		return segment.address();
	}

	public boolean isNull() {
		return segment.isNative() && segment.address() == 0L && segment.byteSize() == 0L;
	}

	public boolean isAlive() {
		return segment.scope().isAlive();
	}

	public boolean isReadOnly() {
		return segment.isReadOnly();
	}

	public OffHeapSlice slice(long offset, long byteSize) {
		return new OffHeapSlice(segment.asSlice(offset, byteSize));
	}

	public OffHeapSlice slice(long offset) {
		return new OffHeapSlice(segment.asSlice(offset));
	}

	public byte getByte(long offset) {
		return segment.get(ValueLayout.JAVA_BYTE, offset);
	}

	public void setByte(long offset, byte value) {
		segment.set(ValueLayout.JAVA_BYTE, offset, value);
	}

	public short getShortLE(long offset) {
		return segment.get(SHORT_LE, offset);
	}

	public void setShortLE(long offset, short value) {
		segment.set(SHORT_LE, offset, value);
	}

	private static long checkedIndexOffset(long index, int shift) {
		if (Long.compareUnsigned(index, Long.MAX_VALUE >>> shift) > 0) {
			throw new IndexOutOfBoundsException("Element index out of range: " + index);
		}
		return index << shift;
	}

	public short getShortAtIndexLE(long index) {
		return segment.get(SHORT_LE, checkedIndexOffset(index, 1));
	}

	public void setShortAtIndexLE(long index, short value) {
		segment.set(SHORT_LE, checkedIndexOffset(index, 1), value);
	}

	public int getIntLE(long offset) {
		return segment.get(INT_LE, offset);
	}

	public void setIntLE(long offset, int value) {
		segment.set(INT_LE, offset, value);
	}

	public int getIntAtIndexLE(long index) {
		return segment.get(INT_LE, checkedIndexOffset(index, 2));
	}

	public void setIntAtIndexLE(long index, int value) {
		segment.set(INT_LE, checkedIndexOffset(index, 2), value);
	}

	public long getLongLE(long offset) {
		return segment.get(LONG_LE, offset);
	}

	public void setLongLE(long offset, long value) {
		segment.set(LONG_LE, offset, value);
	}

	public long getLongAtIndexLE(long index) {
		return segment.get(LONG_LE, checkedIndexOffset(index, 3));
	}

	public void setLongAtIndexLE(long index, long value) {
		segment.set(LONG_LE, checkedIndexOffset(index, 3), value);
	}

	/** Big-endian 64-bit read (e.g., RFC 4122 UUID128 network byte order). */
	public long getLongBE(long offset) {
		return segment.get(LONG_BE, offset);
	}

	/** Big-endian 64-bit write (e.g., RFC 4122 UUID128 network byte order). */
	public void setLongBE(long offset, long value) {
		segment.set(LONG_BE, offset, value);
	}

	public float getFloatLE(long offset) {
		return segment.get(FLOAT_LE, offset);
	}

	public void setFloatLE(long offset, float value) {
		segment.set(FLOAT_LE, offset, value);
	}

	public float getFloatAtIndexLE(long index) {
		return segment.get(FLOAT_LE, checkedIndexOffset(index, 2));
	}

	public void setFloatAtIndexLE(long index, float value) {
		segment.set(FLOAT_LE, checkedIndexOffset(index, 2), value);
	}

	public double getDoubleLE(long offset) {
		return segment.get(DOUBLE_LE, offset);
	}

	public void setDoubleLE(long offset, double value) {
		segment.set(DOUBLE_LE, offset, value);
	}

	public double getDoubleAtIndexLE(long index) {
		return segment.get(DOUBLE_LE, checkedIndexOffset(index, 3));
	}

	public void setDoubleAtIndexLE(long index, double value) {
		segment.set(DOUBLE_LE, checkedIndexOffset(index, 3), value);
	}

	/**
	 * Reads an unsigned little-endian integer of width 2, 4, or 8 bytes at element
	 * {@code index} using overflow-checked index scaling.
	 */
	public long readUnsignedWidthLE(long index, int width) {
		return switch (width) {
			case 2 -> Short.toUnsignedLong(segment.get(SHORT_LE, checkedIndexOffset(index, 1)));
			case 4 -> Integer.toUnsignedLong(segment.get(INT_LE, checkedIndexOffset(index, 2)));
			case 8 -> segment.get(LONG_LE, checkedIndexOffset(index, 3));
			default -> throw new IllegalArgumentException("Unsupported integer width: " + width);
		};
	}

	/**
	 * Writes a little-endian integer of width 2, 4, or 8 bytes at element
	 * {@code index} using overflow-checked index scaling.
	 */
	public void writeUnsignedWidthLE(long index, int width, long value) {
		switch (width) {
			case 2 -> segment.set(SHORT_LE, checkedIndexOffset(index, 1), (short) value);
			case 4 -> segment.set(INT_LE, checkedIndexOffset(index, 2), (int) value);
			case 8 -> segment.set(LONG_LE, checkedIndexOffset(index, 3), value);
			default -> throw new IllegalArgumentException("Unsupported integer width: " + width);
		}
	}

	public void fill(byte value) {
		segment.fill(value);
	}

	public void copyFrom(OffHeapSlice src) {
		segment.copyFrom(src.segment);
	}

	public void copyFrom(OffHeapSlice src, long srcOffset, long dstOffset, long bytes) {
		MemorySegment.copy(src.segment, srcOffset, this.segment, dstOffset, bytes);
	}

	public void copyToByteArray(long srcOffset, byte[] dst, int dstOffset, int length) {
		MemorySegment.copy(this.segment, ValueLayout.JAVA_BYTE, srcOffset, dst, dstOffset, length);
	}

	public void copyFromByteArray(byte[] src, int srcOffset, long dstOffset, int length) {
		MemorySegment.copy(src, srcOffset, this.segment, ValueLayout.JAVA_BYTE, dstOffset, length);
	}

	public void copyToIntArrayLE(long srcOffset, int[] dst, int dstOffset, int count) {
		MemorySegment.copy(this.segment, INT_LE, srcOffset, dst, dstOffset, count);
	}

	public void copyFromIntArrayLE(int[] src, int srcOffset, long dstOffset, int count) {
		MemorySegment.copy(src, srcOffset, this.segment, INT_LE, dstOffset, count);
	}

	public void copyToLongArrayLE(long srcOffset, long[] dst, int dstOffset, int count) {
		MemorySegment.copy(this.segment, LONG_LE, srcOffset, dst, dstOffset, count);
	}

	public void copyFromLongArrayLE(long[] src, int srcOffset, long dstOffset, int count) {
		MemorySegment.copy(src, srcOffset, this.segment, LONG_LE, dstOffset, count);
	}

	public void copyToFloatArrayLE(long srcOffset, float[] dst, int dstOffset, int count) {
		MemorySegment.copy(this.segment, FLOAT_LE, srcOffset, dst, dstOffset, count);
	}

	public void copyFromFloatArrayLE(float[] src, int srcOffset, long dstOffset, int count) {
		MemorySegment.copy(src, srcOffset, this.segment, FLOAT_LE, dstOffset, count);
	}

	public void copyToDoubleArrayLE(long srcOffset, double[] dst, int dstOffset, int count) {
		MemorySegment.copy(this.segment, DOUBLE_LE, srcOffset, dst, dstOffset, count);
	}

	public void copyFromDoubleArrayLE(double[] src, int srcOffset, long dstOffset, int count) {
		MemorySegment.copy(src, srcOffset, this.segment, DOUBLE_LE, dstOffset, count);
	}

	public byte[] toByteArray(long offset, int length) {
		byte[] out = new byte[length];
		copyToByteArray(offset, out, 0, length);
		return out;
	}

	public ByteBuffer asByteBuffer() {
		return segment.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
	}

	public ByteBuffer asByteBuffer(long offset, long length) {
		return segment.asSlice(offset, length).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
	}

	public long mismatch(OffHeapSlice other) {
		return segment.mismatch(other.segment);
	}

	public long mismatch(long srcOffset, long srcEndOffset, OffHeapSlice other, long dstOffset, long dstEndOffset) {
		return MemorySegment.mismatch(this.segment, srcOffset, srcEndOffset, other.segment, dstOffset, dstEndOffset);
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj) {
			return true;
		}
		if (!(obj instanceof OffHeapSlice other)) {
			return false;
		}
		return this.segment.equals(other.segment);
	}

	@Override
	public int hashCode() {
		return segment.hashCode();
	}
}
