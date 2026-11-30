package com.example.mockstalk.domain.trade.benchmark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Test-only metrics for one settle phase (one Rabbit consumer-count × repeat).
 */
public final class ParallelSettlementMetrics {

	private final LongAdder settledCalls = new LongAdder();
	private final LongAdder failures = new LongAdder();
	private final LongAdder lockAcquireFailures = new LongAdder();
	private final LongAdder latencyNanosSum = new LongAdder();
	private final AtomicLong latencySamples = new AtomicLong();
	private final List<String> failureSamples = Collections.synchronizedList(new ArrayList<>());

	private long setupMillis;
	private long settleMillis;
	private int rabbitConsumers;
	private int repeatIndex;
	private int totalOrders;
	private long settledDbCount;
	private long tradeRowCount;
	private long duplicateTradeOrders;
	private long redisLeftover;
	private long queueLeftover;
	private double tps;
	private double avgLatencyMillis;

	public void recordSuccess(long latencyNanos) {
		settledCalls.increment();
		latencyNanosSum.add(latencyNanos);
		latencySamples.incrementAndGet();
	}

	public void recordLockFailure(String message) {
		lockAcquireFailures.increment();
		failures.increment();
		if (failureSamples.size() < 20) {
			failureSamples.add("LOCK: " + message);
		}
	}

	public void recordFailure(String message) {
		failures.increment();
		if (failureSamples.size() < 20) {
			failureSamples.add(message);
		}
	}

	public void finalizeTimingAndDerived(int rabbitConsumers, int repeatIndex, int totalOrders,
		long setupMillis, long settleMillis,
		long settledDbCount, long tradeRowCount, long duplicateTradeOrders, long redisLeftover,
		long queueLeftover) {
		this.rabbitConsumers = rabbitConsumers;
		this.repeatIndex = repeatIndex;
		this.totalOrders = totalOrders;
		this.setupMillis = setupMillis;
		this.settleMillis = settleMillis;
		this.settledDbCount = settledDbCount;
		this.tradeRowCount = tradeRowCount;
		this.duplicateTradeOrders = duplicateTradeOrders;
		this.redisLeftover = redisLeftover;
		this.queueLeftover = queueLeftover;
		this.tps = settleMillis > 0 ? (settledDbCount * 1000.0) / settleMillis : 0.0;
		long samples = latencySamples.get();
		this.avgLatencyMillis = samples > 0
			? (latencyNanosSum.sum() / (double)samples) / 1_000_000.0
			: 0.0;
	}

	public long getSettledCalls() {
		return settledCalls.sum();
	}

	public long getFailures() {
		return failures.sum();
	}

	public long getLockAcquireFailures() {
		return lockAcquireFailures.sum();
	}

	public double liveAvgLatencyMillis() {
		long samples = latencySamples.get();
		return samples > 0 ? (latencyNanosSum.sum() / (double)samples) / 1_000_000.0 : 0.0;
	}

	public long getSetupMillis() {
		return setupMillis;
	}

	public long getSettleMillis() {
		return settleMillis;
	}

	public int getRabbitConsumers() {
		return rabbitConsumers;
	}

	public int getRepeatIndex() {
		return repeatIndex;
	}

	public int getTotalOrders() {
		return totalOrders;
	}

	public long getSettledDbCount() {
		return settledDbCount;
	}

	public long getTradeRowCount() {
		return tradeRowCount;
	}

	public long getDuplicateTradeOrders() {
		return duplicateTradeOrders;
	}

	public long getRedisLeftover() {
		return redisLeftover;
	}

	public long getQueueLeftover() {
		return queueLeftover;
	}

	public double getTps() {
		return tps;
	}

	public double getAvgLatencyMillis() {
		return avgLatencyMillis;
	}

	public List<String> getFailureSamples() {
		return List.copyOf(failureSamples);
	}

	public String toSummaryLine() {
		return String.format(
			"rabbitConsumers=%d repeat=%d orders=%d settled=%d trades=%d dupOrders=%d redisLeft=%d queueLeft=%d "
				+ "setupMs=%d settleMs=%d tps=%.2f avgLatencyMs=%.2f failures=%d lockFail=%d",
			rabbitConsumers, repeatIndex, totalOrders, settledDbCount, tradeRowCount, duplicateTradeOrders,
			redisLeftover, queueLeftover, setupMillis, settleMillis, tps, avgLatencyMillis, getFailures(),
			getLockAcquireFailures());
	}
}
