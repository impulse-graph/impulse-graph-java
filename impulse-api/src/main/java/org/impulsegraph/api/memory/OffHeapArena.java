package org.impulsegraph.api.memory;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Idempotent off-heap {@code Arena} lifecycle facade isolating
 * {@code java.lang.foreign.Arena} for Multi-Release JAR (JDK 21 LTS + JDK
 * 22+/25 LTS) compatibility.
 *
 * <p>
 * Calling {@link #close()} multiple times or concurrently from multiple threads
 * is guaranteed safe and idempotent.
 */
public final class OffHeapArena implements AutoCloseable {

	private final Arena arena;
	private final boolean closeable;
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private OffHeapArena(Arena arena, boolean closeable) {
		this.arena = Objects.requireNonNull(arena, "arena");
		this.closeable = closeable;
	}

	public static OffHeapArena ofShared() {
		return new OffHeapArena(Arena.ofShared(), true);
	}

	public static OffHeapArena ofConfined() {
		return new OffHeapArena(Arena.ofConfined(), true);
	}

	public static OffHeapArena ofAuto() {
		return new OffHeapArena(Arena.ofAuto(), false);
	}

	/**
	 * Wraps an existing FFM {@link Arena}. If {@code closeable} is {@code true},
	 * {@link #close()} will close the wrapped arena at most once.
	 */
	public static OffHeapArena wrap(Arena arena, boolean closeable) {
		return new OffHeapArena(arena, closeable);
	}

	public Arena arena() {
		return arena;
	}

	public OffHeapSlice allocate(long byteSize, long byteAlignment) {
		return OffHeapSlice.of(arena.allocate(byteSize, byteAlignment));
	}

	public OffHeapSlice allocate(long byteSize) {
		return OffHeapSlice.of(arena.allocate(byteSize, 8L));
	}

	public OffHeapSlice mapReadOnly(FileChannel channel, long offset, long size) throws IOException {
		MemorySegment mapped = channel.map(FileChannel.MapMode.READ_ONLY, offset, size, arena);
		return OffHeapSlice.of(mapped);
	}

	public OffHeapSlice mapReadWrite(FileChannel channel, long offset, long size) throws IOException {
		MemorySegment mapped = channel.map(FileChannel.MapMode.READ_WRITE, offset, size, arena);
		return OffHeapSlice.of(mapped);
	}

	public boolean isAlive() {
		return !closed.get() && arena.scope().isAlive();
	}

	@Override
	public void close() {
		if (closeable && closed.compareAndSet(false, true)) {
			try {
				if (arena.scope().isAlive()) {
					arena.close();
				}
			} catch (RuntimeException | Error t) {
				if (arena.scope().isAlive()) {
					closed.set(false);
				}
				throw t;
			}
		}
	}
}
