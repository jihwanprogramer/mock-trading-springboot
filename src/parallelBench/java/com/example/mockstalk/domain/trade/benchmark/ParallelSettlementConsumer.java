package com.example.mockstalk.domain.trade.benchmark;

import java.util.Map;

import org.springframework.stereotype.Component;

import com.example.mockstalk.common.error.CustomRuntimeException;
import com.example.mockstalk.common.error.ExceptionCode;
import com.example.mockstalk.domain.order.cache.CompleteOrderRedisCache;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderCacheDto;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.service.TradeService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Test-only Rabbit settle handler: one message → one {@link TradeService#tradeOrder} call.
 * Production StockPriceListener / RabbitConfig are unused here.
 * <p>
 * Already-settled / duplicate-trade outcomes are treated as idempotent success (Rabbit redelivery safe).
 * Other failures are recorded and swallowed so AUTO-ack drains the bench queue; integrity
 * assertions then fail if SETTLE count &lt; orderCount. Locks are never removed/skipped.
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ParallelSettlementConsumer {

	private final TradeService tradeService;
	private final OrderRepository orderRepository;
	private final StockRepository stockRepository;
	private final CompleteOrderRedisCache completeOrderRedisCache;

	/**
	 * Invoked by the test-only {@code SimpleMessageListenerContainer}.
	 * Successful return → container AUTO-acks the message.
	 */
	public void onBenchSettleMessage(BenchSettleMessage message, Map<Long, OrderCacheDto> redisDtos,
		ParallelSettlementMetrics metrics) {
		long start = System.nanoTime();
		try {
			Order order = orderRepository.findById(message.orderId())
				.orElseThrow(() -> new IllegalStateException("order missing: " + message.orderId()));
			Stock stock = stockRepository.findById(message.stockId())
				.orElseThrow(() -> new IllegalStateException("stock missing: " + message.stockId()));

			OrderCacheDto cachedDto = redisDtos.get(message.orderId());
			if (cachedDto == null) {
				throw new IllegalStateException("missing redis dto for order " + message.orderId());
			}

			tradeService.tradeOrder(order, stock, message.settlePrice());
			completeOrderRedisCache.remove(cachedDto);
			metrics.recordSuccess(System.nanoTime() - start);
		} catch (CustomRuntimeException ex) {
			if (isIdempotentAlreadySettled(ex)) {
				OrderCacheDto cachedDto = redisDtos.get(message.orderId());
				if (cachedDto != null) {
					completeOrderRedisCache.remove(cachedDto);
				}
				metrics.recordSuccess(System.nanoTime() - start);
				log.debug("idempotent already-settled orderId={}", message.orderId());
				return;
			}
			metrics.recordFailure(ex.toString());
			log.warn("bench settle failed orderId={}: {}", message.orderId(), ex.toString());
		} catch (IllegalStateException ex) {
			if (isLockFailure(ex)) {
				metrics.recordLockFailure(ex.getMessage());
			} else {
				metrics.recordFailure(ex.toString());
			}
			log.warn("bench settle failed orderId={}: {}", message.orderId(), ex.toString());
		} catch (RuntimeException ex) {
			Throwable root = rootCause(ex);
			if (root instanceof CustomRuntimeException cre && isIdempotentAlreadySettled(cre)) {
				OrderCacheDto cachedDto = redisDtos.get(message.orderId());
				if (cachedDto != null) {
					completeOrderRedisCache.remove(cachedDto);
				}
				metrics.recordSuccess(System.nanoTime() - start);
				return;
			}
			if (isLockFailure(root)) {
				metrics.recordLockFailure(root.getMessage());
			} else {
				metrics.recordFailure(root.toString());
			}
			log.warn("bench settle failed orderId={}: {}", message.orderId(), root.toString());
		}
	}

	private static boolean isIdempotentAlreadySettled(CustomRuntimeException ex) {
		ExceptionCode code = ex.getExceptionCode();
		return code == ExceptionCode.ORDER_ALREADY_COMPLETED || code == ExceptionCode.ORDER_ALREADY_SETTLED;
	}

	private static boolean isLockFailure(Throwable t) {
		String msg = t.getMessage();
		return msg != null && msg.contains("락 획득 실패");
	}

	private static Throwable rootCause(Throwable t) {
		Throwable cur = t;
		while (cur.getCause() != null && cur.getCause() != cur) {
			cur = cur.getCause();
		}
		return cur;
	}
}
