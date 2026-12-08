package org.impulsegraph.api;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * High-performance thread-safe {@link IdMapper} for 64-bit Long external keys
 * (e.g. database PKs, Snowflake IDs).
 */
@Deprecated(since = "0.11.0", forRemoval = true)
public class LongIdMapper implements IdMapper<Long> {

	private final String domainType;
	private final ConcurrentHashMap<Long, Long> rawToDenseMap = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Long, Long> denseToRawMap = new ConcurrentHashMap<>();
	private final AtomicLong sequence = new AtomicLong(1);

	public LongIdMapper(String domainType) {
		this.domainType = Objects.requireNonNull(domainType, "domainType must not be null");
	}

	@Override
	public String getDomainType() {
		return domainType;
	}

	@Override
	public synchronized long getOrAssignId(Long rawId) {
		Objects.requireNonNull(rawId, "rawId must not be null");
		return rawToDenseMap.computeIfAbsent(rawId, k -> {
			long newId = sequence.getAndIncrement();
			denseToRawMap.put(newId, k);
			return newId;
		});
	}

	@Override
	public synchronized void registerMapping(Long rawId, long denseId) {
		Objects.requireNonNull(rawId, "rawId must not be null");
		Long prevDense = rawToDenseMap.put(rawId, denseId);
		if (prevDense != null && prevDense != denseId) {
			denseToRawMap.remove(prevDense, rawId);
		}
		Long prevRaw = denseToRawMap.put(denseId, rawId);
		if (prevRaw != null && !prevRaw.equals(rawId)) {
			rawToDenseMap.remove(prevRaw, denseId);
		}
		sequence.updateAndGet(current -> Math.max(current, denseId + 1));
	}

	@Override
	public Long getExternalKey(long denseId) {
		return denseToRawMap.get(denseId);
	}

	@Override
	public Long getId(Long rawId) {
		return (rawId == null) ? null : rawToDenseMap.get(rawId);
	}

	@Override
	public int size() {
		return rawToDenseMap.size();
	}

	@Override
	public synchronized void clear() {
		rawToDenseMap.clear();
		denseToRawMap.clear();
		sequence.set(1);
	}
}
