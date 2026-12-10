package com.example.mockstalk.domain.trade.compare;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.data.redis.core.RedisTemplate;

import com.example.mockstalk.common.error.CustomRuntimeException;
import com.example.mockstalk.common.error.ExceptionCode;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.trade.service.TradeService;

/**
 * TEST-ONLY replica of the pre-Rabbit {@code TradeService.settleOrders} full-scan path.
 * <p>
 * <strong>Git evidence</strong>
 * <ul>
 *   <li>{@code 9ff46731^} — active {@code @Scheduled(fixedRate = 1000)} calling
 *       {@code findByOrderStatus(COMPLETED)} (tradeOrder body then commented).</li>
 *   <li>{@code 4504b0ec} / {@code 292e98f8} — commented body used
 *       {@code findAllReadyOrdersWithFetchJoin(COMPLETED)} + Redis {@code stockPrice::{code}}
 *       + LIMIT match + {@code tradeOrder}.</li>
 * </ul>
 * <p>
 * <strong>Labeled differences from historical production</strong>
 * <ol>
 *   <li>Not a Spring {@code @Scheduled} bean — IT drives ticks at 1 Hz (or bursts for scan-count).</li>
 *   <li>Uses <em>current</em> {@link TradeService#tradeOrder} (account lock + UK) so integrity
 *       settle logic is not rewritten for the bench.</li>
 *   <li>Query body = pre-Rabbit fetch-join scan ({@code findAllReadyOrdersWithFetchJoin}), not the
 *       earliest {@code findByOrderStatus} without joins.</li>
 *   <li>Interval = <strong>1000 ms</strong> (original active annotation). Later commented source
 *       showed {@code fixedRate = 10000} with a still-wrong “1초” comment — we do not use 10s.</li>
 * </ol>
 */
public final class LegacySettleSchedulerReplica {

	public static final long INTERVAL_MS = 1_000L;
	private static final String STOCK_PRICE_PREFIX = "stockPrice::";

	private final OrderRepository orderRepository;
	private final RedisTemplate<String, Object> redisTemplate;
	private final TradeService tradeService;

	private final AtomicLong tickCount = new AtomicLong();
	private final AtomicLong fullScanSelectCount = new AtomicLong();
	private final AtomicLong ordersExamined = new AtomicLong();
	private final AtomicLong redisPriceGets = new AtomicLong();
	private final AtomicLong settleAttempts = new AtomicLong();
	private final AtomicLong settleSuccess = new AtomicLong();
	private final AtomicLong settleSkipNoPrice = new AtomicLong();
	private final AtomicLong settleSkipLimit = new AtomicLong();
	private final AtomicLong settleIdempotent = new AtomicLong();
	private final AtomicLong settleFailures = new AtomicLong();
	private final AtomicLong scanQueryNanos = new AtomicLong();
	private final AtomicLong tickWallNanos = new AtomicLong();
	private final AtomicLong maxTickNanos = new AtomicLong();
	private final AtomicLong lastTickNanos = new AtomicLong();

	public LegacySettleSchedulerReplica(
		OrderRepository orderRepository,
		RedisTemplate<String, Object> redisTemplate,
		TradeService tradeService) {
		this.orderRepository = orderRepository;
		this.redisTemplate = redisTemplate;
		this.tradeService = tradeService;
	}

	/**
	 * One historical scheduler tick: full unsettled scan → per-order Redis price → limit match → settle.
	 *
	 * @return wall nanos for this tick
	 */
	public long tick() {
		long tickStart = System.nanoTime();
		tickCount.incrementAndGet();

		long q0 = System.nanoTime();
		List<Order> completeOrders = orderRepository.findAllReadyOrdersWithFetchJoin(OrderStatus.COMPLETED);
		scanQueryNanos.addAndGet(System.nanoTime() - q0);
		fullScanSelectCount.incrementAndGet();
		ordersExamined.addAndGet(completeOrders.size());

		for (Order order : completeOrders) {
			Stock stock = order.getStock();
			if (stock == null || stock.getStockCode() == null) {
				settleFailures.incrementAndGet();
				continue;
			}
			Object priceObject = redisTemplate.opsForValue().get(STOCK_PRICE_PREFIX + stock.getStockCode());
			redisPriceGets.incrementAndGet();
			if (priceObject == null) {
				settleSkipNoPrice.incrementAndGet();
				continue;
			}
			BigDecimal currentPrice;
			try {
				currentPrice = new BigDecimal(priceObject.toString());
			} catch (NumberFormatException ex) {
				settleFailures.incrementAndGet();
				continue;
			}

			if (order.getType() == Type.LIMIT_BUY && currentPrice.compareTo(order.getPrice()) > 0) {
				settleSkipLimit.incrementAndGet();
				continue;
			}
			if (order.getType() == Type.LIMIT_SELL && currentPrice.compareTo(order.getPrice()) < 0) {
				settleSkipLimit.incrementAndGet();
				continue;
			}

			settleAttempts.incrementAndGet();
			try {
				tradeService.tradeOrder(order, stock, currentPrice);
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

		long elapsed = System.nanoTime() - tickStart;
		tickWallNanos.addAndGet(elapsed);
		lastTickNanos.set(elapsed);
		maxTickNanos.accumulateAndGet(elapsed, Math::max);
		return elapsed;
	}

	public void resetCounters() {
		tickCount.set(0);
		fullScanSelectCount.set(0);
		ordersExamined.set(0);
		redisPriceGets.set(0);
		settleAttempts.set(0);
		settleSuccess.set(0);
		settleSkipNoPrice.set(0);
		settleSkipLimit.set(0);
		settleIdempotent.set(0);
		settleFailures.set(0);
		scanQueryNanos.set(0);
		tickWallNanos.set(0);
		maxTickNanos.set(0);
		lastTickNanos.set(0);
	}

	public long getTickCount() {
		return tickCount.get();
	}

	public long getFullScanSelectCount() {
		return fullScanSelectCount.get();
	}

	public long getOrdersExamined() {
		return ordersExamined.get();
	}

	public long getRedisPriceGets() {
		return redisPriceGets.get();
	}

	public long getSettleAttempts() {
		return settleAttempts.get();
	}

	public long getSettleSuccess() {
		return settleSuccess.get();
	}

	public long getSettleIdempotent() {
		return settleIdempotent.get();
	}

	public long getSettleFailures() {
		return settleFailures.get();
	}

	public long getScanQueryMs() {
		return scanQueryNanos.get() / 1_000_000L;
	}

	public long getTickWallMs() {
		return tickWallNanos.get() / 1_000_000L;
	}

	public long getMaxTickMs() {
		return maxTickNanos.get() / 1_000_000L;
	}

	public long getLastTickMs() {
		return lastTickNanos.get() / 1_000_000L;
	}
}
