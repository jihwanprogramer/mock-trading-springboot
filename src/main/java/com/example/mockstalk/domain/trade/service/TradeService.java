package com.example.mockstalk.domain.trade.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import com.example.mockstalk.common.custom_annotation.DistributedLock;
import com.example.mockstalk.common.error.CustomRuntimeException;
import com.example.mockstalk.common.error.ExceptionCode;
import com.example.mockstalk.domain.account.entity.Account;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.holdings.entity.Holdings;
import com.example.mockstalk.domain.holdings.repository.HoldingsRepository;
import com.example.mockstalk.domain.order.cache.CompleteOrderRedisCache;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderCacheDto;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.dto.TradeResponseDto;
import com.example.mockstalk.domain.trade.entity.Trade;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.trade.timing.EventSettleTimingProbe;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class TradeService {

	private final OrderRepository orderRepository;
	private final AccountRepository accountRepository;
	private final HoldingsRepository holdingsRepository;
	private final TradeRepository tradeRepository;
	private final CompleteOrderRedisCache completeOrderRedisCache;
	private final TradeService self;

	/**
	 * Per-stock last <em>successfully processed</em> price event (dup eventId / stale occurredAt defense).
	 * Written only after the handler completes; peek gate does not mutate this map.
	 */
	private final ConcurrentHashMap<Long, AppliedPriceEvent> lastAppliedByStock = new ConcurrentHashMap<>();

	public TradeService(
		OrderRepository orderRepository,
		AccountRepository accountRepository,
		HoldingsRepository holdingsRepository,
		TradeRepository tradeRepository,
		CompleteOrderRedisCache completeOrderRedisCache,
		@Lazy TradeService self) {
		this.orderRepository = orderRepository;
		this.accountRepository = accountRepository;
		this.holdingsRepository = holdingsRepository;
		this.tradeRepository = tradeRepository;
		this.completeOrderRedisCache = completeOrderRedisCache;
		this.self = self;
	}

	@PostConstruct
	public void loadCompletedOrdersToRedis() {
		List<Order> pendingOrders = orderRepository.findAllReadyOrdersWithFetchJoin(OrderStatus.COMPLETED);
		for (Order order : pendingOrders) {
			completeOrderRedisCache.add(order);
		}
	}

	/**
	 * Resolves the lock account id from the <strong>persisted</strong> order row, then settles
	 * under an account-scoped Redisson lock (same account serial; different accounts parallel).
	 */
	public void tradeOrder(Order order, Stock stock, BigDecimal currentPrice) {
		Long orderId = order.getId();
		Long accountId = orderRepository.findAccountIdByOrderId(orderId)
			.orElseThrow(() -> new CustomRuntimeException(ExceptionCode.ORDER_NOT_FOUND));
		self.settleUnderAccountLock(accountId, orderId, stock, currentPrice);
	}

	/**
	 * Account-scoped settle. SpEL key uses the DB-derived {@code accountId} argument.
	 * {@code leaseTime = -1} → Redisson watchdog while the lock is held.
	 */
	@DistributedLock(key = "'account:' + #accountId", waitTime = 5, leaseTime = -1)
	public void settleUnderAccountLock(Long accountId, Long orderId, Stock stock, BigDecimal currentPrice) {
		Order order = orderRepository.findByIdWithAccount(orderId)
			.orElseThrow(() -> new CustomRuntimeException(ExceptionCode.ORDER_NOT_FOUND));

		// Account already join-fetched — avoid a second SELECT under the account lock.
		Account account = order.getAccount();
		if (account == null) {
			throw new CustomRuntimeException(ExceptionCode.ACCOUNT_NOT_FOUND);
		}
		Long persistedAccountId = account.getId();
		if (!persistedAccountId.equals(accountId)) {
			throw new IllegalStateException(
				"account lock key mismatch: lockAccountId=" + accountId + " orderAccountId=" + persistedAccountId);
		}

		if (order.getOrderStatus() == OrderStatus.CANCELED) {
			throw new CustomRuntimeException(ExceptionCode.ORDER_ALREADY_CANCELED);
		}
		// Idempotent redelivery: status SETTLE → reject. Race / orphan trade → uk_trade_order_id below.
		if (order.getOrderStatus() == OrderStatus.SETTLE) {
			throw new CustomRuntimeException(ExceptionCode.ORDER_ALREADY_COMPLETED);
		}

		BigDecimal totalPrice = currentPrice.multiply(BigDecimal.valueOf(order.getQuantity()));
		BigDecimal fee = BigDecimal.ZERO;
		// BUY paths do not mutate Account here (cash reserved at order create). Skip no-op account save
		// under the lock to shrink TX dirty-checking / potential flush work. SELL still credits balance.
		boolean accountMutated = false;

		switch (order.getType()) {
			case MARKET_BUY:
			case LIMIT_BUY:
				Holdings holding = holdingsRepository.findByAccountAndStock(account, stock)
					.orElseGet(() -> Holdings.builder()
						.account(account)
						.stock(stock)
						.averagePrice(BigDecimal.ZERO)
						.quantity(0L)
						.build());

				holding.updateAveragePrice(order.getQuantity(), totalPrice);
				holdingsRepository.save(holding);
				break;
			case MARKET_SELL:
			case LIMIT_SELL:
				Holdings sellHolding = holdingsRepository.findByAccountAndStock(account, stock)
					.orElseThrow(() -> new CustomRuntimeException(ExceptionCode.HOLDINGS_NOT_FOUND));

				sellHolding.decreaseQuantity(order.getQuantity());

				fee = totalPrice.multiply(BigDecimal.valueOf(0.0015));
				BigDecimal afterFee = totalPrice.subtract(fee);
				account.increaseCurrentBalance(afterFee);
				accountMutated = true;

				holdingsRepository.save(sellHolding);
				break;
		}

		order.updateOrderStatus(OrderStatus.SETTLE);
		orderRepository.save(order);
		if (accountMutated) {
			accountRepository.save(account);
		}

		Trade trade = Trade.builder()
			.orderId(order.getId())
			.accountId(account.getId())
			.quantity(order.getQuantity())
			.orderType(order.getType())
			.price(currentPrice)
			.traderDate(LocalDateTime.now())
			.charge(fee.doubleValue())
			.trade(true)
			.build();

		try {
			tradeRepository.saveAndFlush(trade);
		} catch (DataIntegrityViolationException dup) {
			// Unique uk_trade_order_id: concurrent/redelivered settle lost the race after status check
			log.info("duplicate trade insert suppressed for orderId={}: {}", orderId, dup.getMostSpecificCause().toString());
			throw new CustomRuntimeException(ExceptionCode.ORDER_ALREADY_COMPLETED);
		}
	}

	public Slice<TradeResponseDto> findTradeByUserId(UserDetails userDetails, Long accountId, Type orderType,
		LocalDateTime startDate, LocalDateTime endDate, Long lastId, int size) {
		Account account = accountRepository.findById(accountId)
			.orElseThrow(() -> new CustomRuntimeException(ExceptionCode.ACCOUNT_NOT_FOUND));

		if (!account.getUser().getEmail().equals(userDetails.getUsername())) {
			throw new CustomRuntimeException(ExceptionCode.UNAUTHORIZED_ACCOUNT_ACCESS);
		}

		Pageable pageable = PageRequest.of(0, size);

		return tradeRepository.findCursorTradeByAccount(accountId, orderType, startDate, endDate, lastId, pageable);
	}

	/**
	 * Rabbit listener entry: peek-gate duplicate {@code eventId} / stale {@code occurredAt}
	 * against the last <em>successfully applied</em> event, limit-match, then mark watermark.
	 * On exception before mark, the same {@code eventId} remains redeliverable (AUTO no-ACK).
	 */
	public void onPriceUpdated(StockPriceEventDto event) {
		if (event == null || event.getStockId() == null || event.getCurrentPrice() == null) {
			return;
		}
		if (!shouldProcessPriceEvent(event)) {
			log.debug("skip duplicate/stale price event stockId={} eventId={} occurredAt={}",
				event.getStockId(), event.getEventId(), event.getOccurredAt());
			return;
		}
		onPriceUpdated(event.getStockId(), event.getCurrentPrice());
		markPriceEventApplied(event);
	}

	/**
	 * Limit match + settle. Account lock + SETTLE/UK dup guards unchanged (enterprise min-diff).
	 * <p>
	 * Stage B (unsettled search): filter {@link OrderCacheDto} by limit <em>before</em>
	 * {@code findAllById}, then re-validate against the persisted {@link Order} (fail closed).
	 * Entities are loaded only for settle candidates — not the full stock pending list.
	 */
	public void onPriceUpdated(Long stockId, BigDecimal currentPrice) {
		long searchStartNs = System.nanoTime();
		List<OrderCacheDto> cachedOrders = completeOrderRedisCache.getOrders(stockId);
		if (cachedOrders.isEmpty()) {
			if (EventSettleTimingProbe.isEnabled()) {
				EventSettleTimingProbe.recordSearchB(stockId, System.nanoTime() - searchStartNs, 0, 0);
			}
			return;
		}

		List<OrderCacheDto> candidates = new ArrayList<>(cachedOrders.size());
		for (OrderCacheDto dto : cachedOrders) {
			// Cache-only SETTLE tombstones: drop without DB hydrate (fail closed if mis-marked).
			if (dto.getStatus() == OrderStatus.SETTLE) {
				completeOrderRedisCache.remove(dto);
				continue;
			}
			if (isPriceMatchCandidate(dto.getType(), dto.getPrice(), currentPrice)) {
				candidates.add(dto);
			}
		}
		if (candidates.isEmpty()) {
			if (EventSettleTimingProbe.isEnabled()) {
				EventSettleTimingProbe.recordSearchB(
					stockId, System.nanoTime() - searchStartNs, cachedOrders.size(), 0);
			}
			return;
		}

		List<Long> orderIds = candidates.stream()
			.map(OrderCacheDto::getOrderId)
			.toList();

		Map<Long, Order> orderMap = orderRepository.findAllById(orderIds).stream()
			.collect(Collectors.toMap(Order::getId, Function.identity()));

		if (EventSettleTimingProbe.isEnabled()) {
			EventSettleTimingProbe.recordSearchB(
				stockId, System.nanoTime() - searchStartNs, cachedOrders.size(), candidates.size());
		}

		for (OrderCacheDto dto : candidates) {
			Order order = orderMap.get(dto.getOrderId());
			if (order == null) {
				completeOrderRedisCache.remove(dto);
				continue;
			}

			if (order.getOrderStatus() == OrderStatus.SETTLE) {
				completeOrderRedisCache.remove(dto);
				continue;
			}

			// Fail closed: stale/wrong DTO price must not settle; leave entry for a later true match.
			if (!isPriceMatchCandidate(order.getType(), order.getPrice(), currentPrice)) {
				log.debug("skip settle; entity limit mismatch orderId={} dtoPrice={} entityPrice={} current={}",
					order.getId(), dto.getPrice(), order.getPrice(), currentPrice);
				continue;
			}

			try {
				long settleStartNs = System.nanoTime();
				tradeOrder(order, order.getStock(), currentPrice);
				if (EventSettleTimingProbe.isEnabled()) {
					EventSettleTimingProbe.addSettleC(stockId, System.nanoTime() - settleStartNs);
				}
			} catch (CustomRuntimeException ex) {
				if (ex.getExceptionCode() == ExceptionCode.ORDER_ALREADY_COMPLETED
					|| ex.getExceptionCode() == ExceptionCode.ORDER_ALREADY_SETTLED) {
					log.debug("idempotent skip already-settled orderId={}", order.getId());
				} else {
					throw ex;
				}
			}
			completeOrderRedisCache.remove(dto);
		}
	}

	/**
	 * Whether a pending order should be considered for settle at {@code currentPrice}.
	 * LIMIT_BUY: current ≤ limit; LIMIT_SELL: current ≥ limit; MARKET_*: always.
	 * Null type/price on limits → not a candidate (fail closed).
	 */
	static boolean isPriceMatchCandidate(Type type, BigDecimal limitPrice, BigDecimal currentPrice) {
		if (type == null || currentPrice == null) {
			return false;
		}
		return switch (type) {
			case LIMIT_BUY -> limitPrice != null && currentPrice.compareTo(limitPrice) <= 0;
			case LIMIT_SELL -> limitPrice != null && currentPrice.compareTo(limitPrice) >= 0;
			case MARKET_BUY, MARKET_SELL -> true;
		};
	}

	/**
	 * Read-only gate: true if this event should drive limit matching.
	 * Does <strong>not</strong> advance {@link #lastAppliedByStock}.
	 */
	boolean shouldProcessPriceEvent(StockPriceEventDto event) {
		Long stockId = event.getStockId();
		String eventId = event.getEventId();
		Instant occurredAt = event.getOccurredAt();

		// Legacy payloads without metadata always proceed (manual path before eventId existed).
		if (eventId == null && occurredAt == null) {
			return true;
		}

		Instant effectiveAt = occurredAt != null ? occurredAt : Instant.EPOCH;
		AppliedPriceEvent prev = lastAppliedByStock.get(stockId);
		if (prev != null) {
			if (eventId != null && eventId.equals(prev.eventId())) {
				return false;
			}
			if (effectiveAt.isBefore(prev.occurredAt())) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Commit watermark after successful handler work. Legacy payloads (no metadata) are a no-op.
	 */
	void markPriceEventApplied(StockPriceEventDto event) {
		String eventId = event.getEventId();
		Instant occurredAt = event.getOccurredAt();
		if (eventId == null && occurredAt == null) {
			return;
		}
		Instant effectiveAt = occurredAt != null ? occurredAt : Instant.EPOCH;
		lastAppliedByStock.put(event.getStockId(), new AppliedPriceEvent(eventId, effectiveAt));
	}

	/** Peek-only alias for {@link #shouldProcessPriceEvent}. */
	boolean acceptPriceEvent(StockPriceEventDto event) {
		return shouldProcessPriceEvent(event);
	}

	/** Test helper — clears in-memory last-applied table. */
	void clearAppliedPriceEvents() {
		lastAppliedByStock.clear();
	}

	private record AppliedPriceEvent(String eventId, Instant occurredAt) {
	}
}
