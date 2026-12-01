package com.example.mockstalk.domain.trade.timing;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional Stage-4 E2E timing probe. Disabled by default — zero cost in production paths
 * until {@link #enable()} is called from an IT harness.
 * <p>
 * Segment definitions (price-event path, <em>not</em> bench.settle):
 * <ul>
 *   <li><b>A</b> — change-detect → publish+confirm → Redis SET (ingress)</li>
 *   <li><b>B</b> — listener entry → DTO filter / candidate hydrate (search)</li>
 *   <li><b>C</b> — per-candidate tradeOrder / account-lock settle</li>
 * </ul>
 */
public final class EventSettleTimingProbe {

	private static final AtomicBoolean ENABLED = new AtomicBoolean(false);
	private static final ConcurrentHashMap<Long, Sample> BY_STOCK = new ConcurrentHashMap<>();

	private EventSettleTimingProbe() {
	}

	public static void enable() {
		BY_STOCK.clear();
		ENABLED.set(true);
	}

	public static void disable() {
		ENABLED.set(false);
		BY_STOCK.clear();
	}

	public static boolean isEnabled() {
		return ENABLED.get();
	}

	public static Sample sample(Long stockId) {
		return BY_STOCK.get(stockId);
	}

	public static void recordIngressA(Long stockId, String eventId, long segmentANanos) {
		if (!ENABLED.get() || stockId == null) {
			return;
		}
		Sample sample = BY_STOCK.computeIfAbsent(stockId, id -> new Sample());
		sample.eventId = eventId;
		sample.segmentANanos = segmentANanos;
	}

	public static void recordSearchB(Long stockId, long segmentBNanos, int cachedCount, int candidateCount) {
		if (!ENABLED.get() || stockId == null) {
			return;
		}
		Sample sample = BY_STOCK.computeIfAbsent(stockId, id -> new Sample());
		sample.segmentBNanos = segmentBNanos;
		sample.cachedCount = cachedCount;
		sample.candidateCount = candidateCount;
	}

	public static void addSettleC(Long stockId, long segmentCNanosDelta) {
		if (!ENABLED.get() || stockId == null) {
			return;
		}
		Sample sample = BY_STOCK.computeIfAbsent(stockId, id -> new Sample());
		sample.segmentCNanos += segmentCNanosDelta;
		sample.settledCount++;
	}

	/** Mutable timing sample for one stock's latest measured event. */
	public static final class Sample {
		public volatile String eventId;
		public volatile long segmentANanos;
		public volatile long segmentBNanos;
		public volatile long segmentCNanos;
		public volatile int cachedCount;
		public volatile int candidateCount;
		public volatile int settledCount;

		public long segmentAMs() {
			return segmentANanos / 1_000_000L;
		}

		public long segmentBMs() {
			return segmentBNanos / 1_000_000L;
		}

		public long segmentCMs() {
			return segmentCNanos / 1_000_000L;
		}
	}
}
