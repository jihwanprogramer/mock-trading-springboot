package com.example.mockstalk.domain.trade.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.mockstalk.domain.account.entity.Account;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.holdings.repository.HoldingsRepository;
import com.example.mockstalk.domain.order.cache.CompleteOrderRedisCache;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderCacheDto;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.repository.TradeRepository;

@ExtendWith(MockitoExtension.class)
class TradeServicePriceBridgeTest {

	@Mock
	private OrderRepository orderRepository;
	@Mock
	private AccountRepository accountRepository;
	@Mock
	private HoldingsRepository holdingsRepository;
	@Mock
	private TradeRepository tradeRepository;
	@Mock
	private CompleteOrderRedisCache completeOrderRedisCache;
	@Mock
	private TradeService self;

	private TradeService tradeService;

	@BeforeEach
	void setUp() {
		tradeService = new TradeService(
			orderRepository,
			accountRepository,
			holdingsRepository,
			tradeRepository,
			completeOrderRedisCache,
			self);
		tradeService.clearAppliedPriceEvents();
	}

	@Test
	@DisplayName("duplicate eventId: second delivery does not settle again")
	void duplicateEventId_noDoubleSettle() {
		Long stockId = 1L;
		String eventId = "evt-dup-1";
		Instant at = Instant.parse("2026-12-01T02:00:00Z");
		OrderFixture fx = fixture(stockId, 100L, 10L, "10000");

		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(fx.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));

		StockPriceEventDto event = new StockPriceEventDto(stockId, "005930", new BigDecimal("9900"), eventId, at);
		tradeService.onPriceUpdated(event);
		tradeService.onPriceUpdated(event);

		verify(self, times(1)).settleUnderAccountLock(eq(10L), eq(100L), eq(fx.stock), eq(new BigDecimal("9900")));
	}

	@Test
	@DisplayName("stale occurredAt older than last-applied is ignored")
	void staleOccurredAt_ignored() {
		Long stockId = 1L;
		OrderFixture fx = fixture(stockId, 100L, 10L, "10000");
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(fx.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));

		Instant newer = Instant.parse("2026-12-01T02:00:10Z");
		Instant older = Instant.parse("2026-12-01T02:00:00Z");
		tradeService.onPriceUpdated(new StockPriceEventDto(stockId, "005930", new BigDecimal("9900"), "e-new", newer));
		tradeService.onPriceUpdated(new StockPriceEventDto(stockId, "005930", new BigDecimal("9800"), "e-old", older));

		verify(self, times(1)).settleUnderAccountLock(any(), any(), any(), any());
		verify(self).settleUnderAccountLock(eq(10L), eq(100L), eq(fx.stock), eq(new BigDecimal("9900")));
	}

	@Test
	@DisplayName("4 concurrent different-stock orders each settle once")
	void fourConcurrentDifferentOrders_allSettle() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger settleCalls = new AtomicInteger();
		List<Future<?>> futures = new ArrayList<>();

		for (int i = 0; i < 4; i++) {
			long stockId = i + 1L;
			long orderId = 100L + i;
			long accountId = 10L + i;
			OrderFixture fx = fixture(stockId, orderId, accountId, "10000");
			when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
			when(orderRepository.findAllById(List.of(orderId))).thenReturn(List.of(fx.order));
			when(orderRepository.findAccountIdByOrderId(orderId)).thenReturn(Optional.of(accountId));

			String eventId = "evt-" + i + "-" + UUID.randomUUID();
			Instant at = Instant.parse("2026-12-01T02:00:00Z").plusSeconds(i);
			StockPriceEventDto event = new StockPriceEventDto(
				stockId, "CODE" + i, new BigDecimal("9900"), eventId, at);

			futures.add(pool.submit(() -> {
				start.await();
				tradeService.onPriceUpdated(event);
				settleCalls.incrementAndGet();
				return null;
			}));
		}

		start.countDown();
		for (Future<?> f : futures) {
			f.get(10, TimeUnit.SECONDS);
		}
		pool.shutdown();
		assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
		assertThat(settleCalls.get()).isEqualTo(4);

		for (int i = 0; i < 4; i++) {
			verify(self).settleUnderAccountLock(
				eq(10L + i), eq(100L + i), any(Stock.class), eq(new BigDecimal("9900")));
		}
		verify(self, times(4)).settleUnderAccountLock(any(), any(), any(), any());
	}

	@Test
	@DisplayName("legacy DTO without eventId/occurredAt still matches (no stale gate)")
	void legacyPayload_stillSettles() {
		Long stockId = 1L;
		OrderFixture fx = fixture(stockId, 100L, 10L, "10000");
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(fx.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));

		tradeService.onPriceUpdated(new StockPriceEventDto(stockId, new BigDecimal("9900")));

		verify(self).settleUnderAccountLock(eq(10L), eq(100L), eq(fx.stock), eq(new BigDecimal("9900")));
	}

	@Test
	@DisplayName("peek alone does not mark; mark after success rejects same eventId")
	void peekDoesNotMark_markAfterSuccessRejectsDuplicateId() {
		StockPriceEventDto first = new StockPriceEventDto(1L, "A", new BigDecimal("1"), "same", Instant.now());
		assertThat(tradeService.shouldProcessPriceEvent(first)).isTrue();
		assertThat(tradeService.shouldProcessPriceEvent(first)).isTrue(); // peek does not mutate
		tradeService.markPriceEventApplied(first);
		assertThat(tradeService.shouldProcessPriceEvent(first)).isFalse();
	}

	@Test
	@DisplayName("P1 success path: watermark set; same eventId does not settle twice")
	void successPath_marksWatermark_noDoubleSettle() {
		Long stockId = 1L;
		OrderFixture fx = fixture(stockId, 100L, 10L, "10000");
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(fx.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));

		StockPriceEventDto event = new StockPriceEventDto(
			stockId, "005930", new BigDecimal("9900"), "evt-ok", Instant.parse("2026-12-01T02:00:00Z"));
		tradeService.onPriceUpdated(event);
		tradeService.onPriceUpdated(event);

		verify(self, times(1)).settleUnderAccountLock(eq(10L), eq(100L), eq(fx.stock), eq(new BigDecimal("9900")));
		assertThat(tradeService.shouldProcessPriceEvent(event)).isFalse();
	}

	@Test
	@DisplayName("P1 fail before watermark: same eventId redelivery retries settle")
	void failBeforeWatermark_sameEventIdRedeliveryRetries() {
		Long stockId = 1L;
		OrderFixture fx = fixture(stockId, 100L, 10L, "10000");
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(fx.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));
		doThrow(new RuntimeException("mid-settle crash"))
			.doNothing()
			.when(self).settleUnderAccountLock(any(), any(), any(), any());

		StockPriceEventDto event = new StockPriceEventDto(
			stockId, "005930", new BigDecimal("9900"), "evt-crash", Instant.parse("2026-12-01T02:10:00Z"));

		assertThatThrownBy(() -> tradeService.onPriceUpdated(event))
			.isInstanceOf(RuntimeException.class)
			.hasMessageContaining("mid-settle crash");
		assertThat(tradeService.shouldProcessPriceEvent(event)).isTrue();

		tradeService.onPriceUpdated(event); // redelivery
		verify(self, times(2)).settleUnderAccountLock(eq(10L), eq(100L), eq(fx.stock), eq(new BigDecimal("9900")));
		assertThat(tradeService.shouldProcessPriceEvent(event)).isFalse();
	}

	@Test
	@DisplayName("P1 redelivery after DB settle: idempotent via ORDER_ALREADY_COMPLETED")
	void redeliveryAfterDbSettle_idempotentSkip() {
		Long stockId = 1L;
		OrderFixture fx = fixture(stockId, 100L, 10L, "10000");
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(fx.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(fx.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));
		doThrow(new com.example.mockstalk.common.error.CustomRuntimeException(
			com.example.mockstalk.common.error.ExceptionCode.ORDER_ALREADY_COMPLETED))
			.when(self).settleUnderAccountLock(any(), any(), any(), any());

		StockPriceEventDto event = new StockPriceEventDto(
			stockId, "005930", new BigDecimal("9900"), "evt-settled", Instant.parse("2026-12-01T02:20:00Z"));

		// First delivery: settle TX already committed elsewhere → idempotent skip, watermark still marks
		tradeService.onPriceUpdated(event);
		verify(self, times(1)).settleUnderAccountLock(any(), any(), any(), any());
		assertThat(tradeService.shouldProcessPriceEvent(event)).isFalse();

		// Same eventId after success → no second settle attempt
		tradeService.onPriceUpdated(event);
		verify(self, times(1)).settleUnderAccountLock(any(), any(), any(), any());
	}

	private static OrderFixture fixture(long stockId, long orderId, long accountId, String limit) {
		Account account = Account.builder()
			.id(accountId)
			.currentBalance(new BigDecimal("1000000"))
			.initialBalance(new BigDecimal("1000000"))
			.build();
		Stock stock = Stock.builder().id(stockId).stockCode("S" + stockId).stockName("n" + stockId).build();
		Order order = Order.builder()
			.id(orderId)
			.account(account)
			.stock(stock)
			.quantity(1L)
			.price(new BigDecimal(limit))
			.totalPrice(new BigDecimal(limit))
			.type(Type.LIMIT_BUY)
			.orderStatus(OrderStatus.COMPLETED)
			.build();
		return new OrderFixture(stock, order, OrderCacheDto.from(order));
	}

	private record OrderFixture(Stock stock, Order order, OrderCacheDto dto) {
	}
}
