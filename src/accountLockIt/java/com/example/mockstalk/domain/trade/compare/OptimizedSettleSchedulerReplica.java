package com.example.mockstalk.domain.trade.compare;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.data.redis.core.RedisTemplate;

import com.example.mockstalk.common.error.CustomRuntimeException;
import com.example.mockstalk.common.error.ExceptionCode;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.trade.service.TradeService;

/**
 * TEST-ONLY Optimized Scheduler arm: 100 ms poll, Redis price change-detection, stock-scoped
 * pending queries, current {@link TradeService#tradeOrder}. No RabbitMQ on this path.
 * <p>
 * <strong>Change detection (cost counted in-window):</strong> each tick GETs
 * {@code stockPrice::{code}} for every watched symbol and compares to an in-memory last-seen map.
 * DB work runs only for symbols whose price string changed; idle ticks skip SQL entirely.
 * <p>
 * Cadence: IT drives {@link ScheduleMode#FIXED_RATE} or {@link ScheduleMode#FIXED_DELAY} and
 * records actual inter-tick intervals + start lag/slippage vs the 100 ms target.
 */
public final class OptimizedSettleSchedulerReplica {

	public static final long INTERVAL_MS = 100L;
	private static final String STOCK_PRICE_PREFIX = "stockPrice::";

	public enum ScheduleMode {
		FIXED_RATE,
		FIXED_DELAY
	}

	public record WatchedStock(long stockId, String stockCode) {
	}

	private final OrderRepository orderRepository;
	private final RedisTemplate<String, Object> redisTemplate;
	private final TradeService tradeService;

	private final List<WatchedStock> watched = new ArrayList<>();
	/** Last observed Redis price string per stockCode (null = never observed). */
	private final Map<String, String> lastSeenPrice = new LinkedHashMap<>();

	private final AtomicLong tickCount = new AtomicLong();
	private final AtomicLong idleSkipTicks = new AtomicLong();
	private final AtomicLong detectionRedisGets = new AtomicLong();
	private final AtomicLong changedSymbolDetections = new AtomicLong();
	private final AtomicLong stockScopedSelectCount = new AtomicLong();
	private final AtomicLong ordersExamined = new AtomicLong();
	private final AtomicLong settleAttempts = new AtomicLong();
	private final AtomicLong settleSuccess = new AtomicLong();
	private final AtomicLong settleSkipLimit = new AtomicLong();
	private final AtomicLong settleIdempotent = new AtomicLong();
	private final AtomicLong settleFailures = new AtomicLong();
	private final AtomicLong detectionNanos = new AtomicLong();
	private final AtomicLong scopedQueryNanos = new AtomicLong();
	private final AtomicLong tickWallNanos = new AtomicLong();
	private final AtomicLong maxTickNanos = new AtomicLong();
	private final AtomicLong lastTickNanos = new AtomicLong();

	private final AtomicLong intervalSamples = new AtomicLong();
	private final AtomicLong intervalSumNanos = new AtomicLong();
	private final AtomicLong intervalMaxNanos = new AtomicLong();
	private final AtomicLong lagSumNanos = new AtomicLong();
	private final AtomicLong lagMaxNanos = new AtomicLong();
	private final AtomicLong lagSamples = new AtomicLong();

	private long lastTickStartNanos = 0L;
	private ScheduleMode lastMode = ScheduleMode.FIXED_RATE;

	public OptimizedSettleSchedulerReplica(
		OrderRepository orderRepository,
		RedisTemplate<String, Object> redisTemplate,
		TradeService tradeService) {
		this.orderRepository = orderRepository;
		this.redisTemplate = redisTemplate;
		this.tradeService = tradeService;
	}

	public void clearWatch() {
		watched.clear();
		lastSeenPrice.clear();
	}

	public void watch(Stock stock) {
		if (stock == null || stock.getId() == null || stock.getStockCode() == null) {
			return;
		}
		watched.add(new WatchedStock(stock.getId(), stock.getStockCode()));
	}

	public void watchAll(List<Stock> stocks) {
		clearWatch();
		if (stocks == null) {
			return;
		}
		for (Stock stock : stocks) {
			watch(stock);
		}
	}

	/**
	 * Seed last-seen from Redis without counting as a change or metric tick.
	 * Call after price seed / before measurement {@link #resetCounters()}.
	 */
	public void baselineFromRedis() {
		for (WatchedStock w : watched) {
			Object priceObject = redisTemplate.opsForValue().get(STOCK_PRICE_PREFIX + w.stockCode());
			if (priceObject == null) {
				lastSeenPrice.remove(w.stockCode());
			} else {
				lastSeenPrice.put(w.stockCode(), priceObject.toString());
			}
		}
	}

	/**
	 * One Optimized tick: detect changed symbols (Redis GETs) → scoped DB only if needed → settle.
	 *
	 * @return wall nanos for this tick
	 */
	public long tick() {
		long tickStart = System.nanoTime();
		tickCount.incrementAndGet();

		List<ChangedPrice> changed = detectChanged();
		if (changed.isEmpty()) {
			idleSkipTicks.incrementAndGet();
			return finishTick(tickStart);
		}

		for (ChangedPrice cp : changed) {
			long q0 = System.nanoTime();
			List<Order> pending = orderRepository.findAllReadyOrdersByStock(cp.stockId);
			scopedQueryNanos.addAndGet(System.nanoTime() - q0);
			stockScopedSelectCount.incrementAndGet();
			ordersExamined.addAndGet(pending.size());

			for (Order order : pending) {
				if (order.getType() == Type.LIMIT_BUY && cp.price.compareTo(order.getPrice()) > 0) {
					settleSkipLimit.incrementAndGet();
					continue;
				}
				if (order.getType() == Type.LIMIT_SELL && cp.price.compareTo(order.getPrice()) < 0) {
					settleSkipLimit.incrementAndGet();
					continue;
				}
				settleAttempts.incrementAndGet();
				try {
					tradeService.tradeOrder(order, order.getStock(), cp.price);
					settleSuccess.incrementAndGet();
				} catch (CustomRuntimeException ex) {
					if (ex.getExceptionCode() == ExceptionCode.ORDER_ALREADY_COMPLETED
						|| ex.getExceptionCode() == ExceptionCode.ORDER_ALREADY_SETTLED) {
						settleIdempotent.incrementAndGet();
					} else {
						settleFailures.incrementAndGet();
					}
				} catch (RuntimeException ex) {
					settleFailures.incrementAndGet();
				}
			}
		}
		return finishTick(tickStart);
	}

	/**
	 * Sleep to honor {@code mode} cadence after a tick that started at {@code tickStartNanos}.
	 * Records actual inter-start interval and lag vs the 100 ms target for FIXED_RATE.
	 */
	public void awaitCadence(ScheduleMode mode, long tickStartNanos, long tickWallNanos) throws InterruptedException {
		lastMode = mode;
		if (lastTickStartNanos > 0L) {
			long interval = tickStartNanos - lastTickStartNanos;
			intervalSamples.incrementAndGet();
			intervalSumNanos.addAndGet(interval);
			intervalMaxNanos.accumulateAndGet(interval, Math::max);
		}
		lastTickStartNanos = tickStartNanos;

		if (mode == ScheduleMode.FIXED_DELAY) {
			TimeUnit.MILLISECONDS.sleep(INTERVAL_MS);
			return;
		}
		// FIXED_RATE: target starts every INTERVAL_MS from this tick's start
		long targetNext = tickStartNanos + TimeUnit.MILLISECONDS.toNanos(INTERVAL_MS);
		long now = System.nanoTime();
		long lag = now - (tickStartNanos + tickWallNanos);
		// lag of completion past ideal end is tracked via start slip on next call;
		// sleep remaining until targetNext
		long sleepNs = targetNext - now;
		if (sleepNs > 0L) {
			TimeUnit.NANOSECONDS.sleep(sleepNs);
		} else {
			// slipped: record how late we are relative to the schedule slot
			lagSamples.incrementAndGet();
			long slip = -sleepNs;
			lagSumNanos.addAndGet(slip);
			lagMaxNanos.accumulateAndGet(slip, Math::max);
		}
	}

	/**
	 * Drive ticks until {@code deadlineMs}, applying cadence. Returns wall ms of the loop.
	 */
	public long runUntil(long deadlineMs, ScheduleMode mode) throws InterruptedException {
		long start = System.nanoTime();
		long expectedSlot = start;
		while (System.currentTimeMillis() < deadlineMs) {
			long tickStart = System.nanoTime();
			if (mode == ScheduleMode.FIXED_RATE && lastTickStartNanos > 0L) {
				long slip = tickStart - expectedSlot;
				if (slip > 0L) {
					lagSamples.incrementAndGet();
					lagSumNanos.addAndGet(slip);
					lagMaxNanos.accumulateAndGet(slip, Math::max);
				}
			}
			long wall = tick();
			awaitCadence(mode, tickStart, wall);
			if (mode == ScheduleMode.FIXED_RATE) {
				expectedSlot += TimeUnit.MILLISECONDS.toNanos(INTERVAL_MS);
				// Resync expected slot forward if we fell more than one interval behind
				long now = System.nanoTime();
				while (expectedSlot + TimeUnit.MILLISECONDS.toNanos(INTERVAL_MS) < now) {
					expectedSlot += TimeUnit.MILLISECONDS.toNanos(INTERVAL_MS);
				}
			}
		}
		return (System.nanoTime() - start) / 1_000_000L;
	}

	public void resetCounters() {
		tickCount.set(0);
		idleSkipTicks.set(0);
		detectionRedisGets.set(0);
		changedSymbolDetections.set(0);
		stockScopedSelectCount.set(0);
		ordersExamined.set(0);
		settleAttempts.set(0);
		settleSuccess.set(0);
		settleSkipLimit.set(0);
		settleIdempotent.set(0);
		settleFailures.set(0);
		detectionNanos.set(0);
		scopedQueryNanos.set(0);
		tickWallNanos.set(0);
		maxTickNanos.set(0);
		lastTickNanos.set(0);
		intervalSamples.set(0);
		intervalSumNanos.set(0);
		intervalMaxNanos.set(0);
		lagSumNanos.set(0);
		lagMaxNanos.set(0);
		lagSamples.set(0);
		lastTickStartNanos = 0L;
	}

	public Map<String, Object> cadenceExtras() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("scheduleMode", lastMode.name());
		m.put("targetIntervalMs", INTERVAL_MS);
		m.put("actualIntervalMeanMs", meanIntervalMs());
		m.put("actualIntervalMaxMs", intervalMaxNanos.get() / 1_000_000L);
		m.put("lagMeanMs", meanLagMs());
		m.put("lagMaxMs", lagMaxNanos.get() / 1_000_000L);
		m.put("lagSamples", lagSamples.get());
		m.put("idleSkipTicks", idleSkipTicks.get());
		m.put("detectionRedisGets", detectionRedisGets.get());
		m.put("changedSymbolDetections", changedSymbolDetections.get());
		m.put("stockScopedSelectCount", stockScopedSelectCount.get());
		m.put("detectionMs", detectionNanos.get() / 1_000_000L);
		m.put("scopedQueryMs", scopedQueryNanos.get() / 1_000_000L);
		m.put("tickWallMs", tickWallNanos.get() / 1_000_000L);
		m.put("maxTickMs", maxTickNanos.get() / 1_000_000L);
		m.put("ticks", tickCount.get());
		return m;
	}

	public long getTickCount() {
		return tickCount.get();
	}

	public long getIdleSkipTicks() {
		return idleSkipTicks.get();
	}

	public long getDetectionRedisGets() {
		return detectionRedisGets.get();
	}

	public long getChangedSymbolDetections() {
		return changedSymbolDetections.get();
	}

	public long getStockScopedSelectCount() {
		return stockScopedSelectCount.get();
	}

	public long getOrdersExamined() {
		return ordersExamined.get();
	}

	public long getSettleSuccess() {
		return settleSuccess.get();
	}

	public long getSettleFailures() {
		return settleFailures.get();
	}

	public long getSettleIdempotent() {
		return settleIdempotent.get();
	}

	public long getFullScanSelectCount() {
		return 0L; // Optimized never full-scans
	}

	public long meanIntervalMs() {
		long n = intervalSamples.get();
		if (n == 0L) {
			return -1L;
		}
		return (intervalSumNanos.get() / n) / 1_000_000L;
	}

	public long meanLagMs() {
		long n = lagSamples.get();
		if (n == 0L) {
			return 0L;
		}
		return (lagSumNanos.get() / n) / 1_000_000L;
	}

	private List<ChangedPrice> detectChanged() {
		long d0 = System.nanoTime();
		List<ChangedPrice> changed = new ArrayList<>();
		for (WatchedStock w : watched) {
			Object priceObject = redisTemplate.opsForValue().get(STOCK_PRICE_PREFIX + w.stockCode());
			detectionRedisGets.incrementAndGet();
			String current = priceObject == null ? null : priceObject.toString();
			String previous = lastSeenPrice.get(w.stockCode());
			boolean isChange = current != null && (previous == null || !previous.equals(current));
			if (current != null) {
				lastSeenPrice.put(w.stockCode(), current);
			} else {
				lastSeenPrice.remove(w.stockCode());
			}
			if (isChange) {
				try {
					changed.add(new ChangedPrice(w.stockId(), w.stockCode(), new BigDecimal(current)));
					changedSymbolDetections.incrementAndGet();
				} catch (NumberFormatException ex) {
					settleFailures.incrementAndGet();
				}
			}
		}
		detectionNanos.addAndGet(System.nanoTime() - d0);
		return changed;
	}

	private long finishTick(long tickStart) {
		long elapsed = System.nanoTime() - tickStart;
		tickWallNanos.addAndGet(elapsed);
		lastTickNanos.set(elapsed);
		maxTickNanos.accumulateAndGet(elapsed, Math::max);
		return elapsed;
	}

	private record ChangedPrice(long stockId, String stockCode, BigDecimal price) {
	}
}
