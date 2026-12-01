package com.example.mockstalk.domain.trade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.common.error.CustomRuntimeException;
import com.example.mockstalk.common.error.ExceptionCode;
import com.example.mockstalk.common.websocket.KoreaWebSocketClient;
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
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.entity.Trade;
import com.example.mockstalk.domain.trade.listener.StockPriceListener;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.trade.service.StockPriceEventPublisher;
import com.example.mockstalk.domain.trade.service.TradeService;

/**
 * Mock-only integration verify for WS → Redis → Rabbit → Listener → TradeService (P2 publish path).
 * <strong>Not</strong> live KIS / broker — see {@code StockPricePublishConfirmIT} for real broker.
 */
@Tag("mock")
@ExtendWith(MockitoExtension.class)
class WsRabbitPriceBridgeE2ETest {

	@Mock
	private RedisTemplate<String, Object> redisTemplate;
	@Mock
	private ValueOperations<String, Object> valueOperations;
	@Mock
	private StockRepository stockRepository;
	@Mock
	private RabbitTemplate rabbitTemplate;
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

	private final Map<String, String> redisPrices = new ConcurrentHashMap<>();
	private final Map<String, Long> stockCodeToId = new ConcurrentHashMap<>();
	private final List<StockPriceEventDto> published = new CopyOnWriteArrayList<>();
	private final List<Trade> trades = new CopyOnWriteArrayList<>();
	private final Map<Long, OrderStatus> orderStatus = new ConcurrentHashMap<>();
	private final List<OrderCacheDto> redisRemoved = new CopyOnWriteArrayList<>();

	private KoreaWebSocketClient wsClient;
	private StockPriceEventPublisher publisher;
	private TradeService tradeService;
	private StockPriceListener listener;

	@BeforeEach
	void setUp() {
		redisPrices.clear();
		stockCodeToId.clear();
		published.clear();
		trades.clear();
		orderStatus.clear();
		redisRemoved.clear();

		lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
		lenient().doAnswer(inv -> {
			String key = inv.getArgument(0);
			if (key.startsWith("stockPrice::")) {
				return redisPrices.get(key);
			}
			if (key.startsWith("stockCode:")) {
				return stockCodeToId.get(key);
			}
			return null;
		}).when(valueOperations).get(any());
		lenient().doAnswer(inv -> {
			String key = inv.getArgument(0);
			Object val = inv.getArgument(1);
			if (key.startsWith("stockPrice::")) {
				redisPrices.put(key, String.valueOf(val));
			}
			return null;
		}).when(valueOperations).set(any(), any(), any(Duration.class));

		ackCapturingPublisher();

		publisher = new StockPriceEventPublisher(rabbitTemplate, 3, 200, 0);
		wsClient = new KoreaWebSocketClient(redisTemplate, stockRepository, publisher);

		tradeService = new TradeService(
			orderRepository,
			accountRepository,
			holdingsRepository,
			tradeRepository,
			completeOrderRedisCache,
			self);
		listener = new StockPriceListener(tradeService);

		lenient().doAnswer(inv -> {
			Long orderId = inv.getArgument(1);
			BigDecimal price = inv.getArgument(3);
			OrderStatus current = orderStatus.getOrDefault(orderId, OrderStatus.COMPLETED);
			if (current == OrderStatus.SETTLE) {
				throw new CustomRuntimeException(ExceptionCode.ORDER_ALREADY_COMPLETED);
			}
			orderStatus.put(orderId, OrderStatus.SETTLE);
			trades.add(Trade.builder()
				.orderId(orderId)
				.accountId(inv.getArgument(0))
				.quantity(1L)
				.orderType(Type.LIMIT_BUY)
				.price(price)
				.traderDate(LocalDateTime.now())
				.charge(0)
				.trade(true)
				.build());
			return null;
		}).when(self).settleUnderAccountLock(any(), any(), any(), any());

		lenient().doAnswer(inv -> {
			redisRemoved.add(inv.getArgument(0));
			return null;
		}).when(completeOrderRedisCache).remove(any());
	}

	@Test
	@DisplayName("[mock] S1 same price → no Rabbit publish")
	void s1_samePrice_noPublish() {
		seedStock("005930", 1L);
		assertThat(wsClient.processPriceTick("005930", "10000")).isTrue();
		assertThat(published).hasSize(1);
		assertThat(wsClient.processPriceTick("005930", "10000")).isFalse();
		assertThat(published).hasSize(1);
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("10000");
	}

	@Test
	@DisplayName("[mock] S2 price change → exactly one publish + SET after ACK")
	void s2_priceChange_onePublish() {
		seedStock("005930", 1L);
		redisPrices.put("stockPrice::005930", "10000");
		assertThat(wsClient.processPriceTick("005930", "10100")).isTrue();
		assertThat(published).hasSize(1);
		assertThat(published.get(0).getCurrentPrice()).isEqualByComparingTo("10100");
		assertThat(published.get(0).getEventId()).isNotBlank();
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("10100");
	}

	@Test
	@DisplayName("[mock] S3 4 symbols concurrent events → 4 publishes")
	void s3_fourSymbolsConcurrent_fourPublishes() throws Exception {
		for (int i = 0; i < 4; i++) {
			seedStock("S" + i, (long)(i + 1));
		}
		ExecutorService pool = Executors.newFixedThreadPool(4);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Boolean>> futures = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			String code = "S" + i;
			String price = String.valueOf(10000 + i);
			futures.add(pool.submit(() -> {
				start.await();
				return wsClient.processPriceTick(code, price);
			}));
		}
		start.countDown();
		int publishedFlags = 0;
		for (Future<Boolean> f : futures) {
			if (Boolean.TRUE.equals(f.get(5, TimeUnit.SECONDS))) {
				publishedFlags++;
			}
		}
		pool.shutdown();
		assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
		assertThat(publishedFlags).isEqualTo(4);
		assertThat(published).hasSize(4);
		assertThat(published).extracting(StockPriceEventDto::getStockId)
			.containsExactlyInAnyOrder(1L, 2L, 3L, 4L);
	}

	@Test
	@DisplayName("[mock] S4 GATE: 4 different orders settle → Trade 4")
	void s4_fourOrders_tradeCountFour() {
		List<OrderFixture> fixtures = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			fixtures.add(prepareMatchingOrder(i + 1L, 100L + i, 10L + i, "10000"));
		}
		for (OrderFixture fx : fixtures) {
			StockPriceEventDto event = new StockPriceEventDto(
				fx.stockId, fx.code, new BigDecimal("9900"),
				"evt-s4-" + fx.orderId, Instant.parse("2026-12-01T02:10:00Z").plusSeconds(fx.orderId));
			listener.onPriceUpdated(event);
		}
		assertThat(trades).hasSize(4);
		assertThat(orderStatus.values()).containsOnly(OrderStatus.SETTLE);
		assertThat(trades).extracting(Trade::getOrderId)
			.containsExactlyInAnyOrder(100L, 101L, 102L, 103L);
		assertThat(redisRemoved).hasSize(4);
	}

	@Test
	@DisplayName("[mock] S5 GATE: dup events same order → Trade 1")
	void s5_dupEvents_tradeCountOne() {
		prepareMatchingOrder(1L, 200L, 20L, "10000");
		StockPriceEventDto event = new StockPriceEventDto(
			1L, "005930", new BigDecimal("9900"), "evt-dup", Instant.parse("2026-12-01T02:20:00Z"));

		listener.onPriceUpdated(event);
		listener.onPriceUpdated(event); // redelivery / dup

		assertThat(trades).hasSize(1);
		assertThat(orderStatus.get(200L)).isEqualTo(OrderStatus.SETTLE);
		verify(self, times(1)).settleUnderAccountLock(eq(20L), eq(200L), any(), eq(new BigDecimal("9900")));
	}

	@Test
	@DisplayName("[mock] S6 GATE: stale older event → no overwrite / wrong settle")
	void s6_staleOlder_noWrongSettle() {
		prepareMatchingOrder(1L, 300L, 30L, "10000");
		Instant newer = Instant.parse("2026-12-01T02:30:10Z");
		Instant older = Instant.parse("2026-12-01T02:30:00Z");

		listener.onPriceUpdated(new StockPriceEventDto(
			1L, "005930", new BigDecimal("9900"), "evt-new", newer));
		listener.onPriceUpdated(new StockPriceEventDto(
			1L, "005930", new BigDecimal("5000"), "evt-old", older));

		assertThat(trades).hasSize(1);
		assertThat(trades.get(0).getPrice()).isEqualByComparingTo("9900");
		verify(self, never()).settleUnderAccountLock(any(), any(), any(), eq(new BigDecimal("5000")));
	}

	@Test
	@DisplayName("[mock] S7a P1: mid-settle fail then same eventId redelivery settles once")
	void s7_consumerFail_sameEventIdRedeliverySettles() {
		prepareMatchingOrder(1L, 400L, 40L, "10000");
		AtomicInteger attempts = new AtomicInteger();
		doAnswer(inv -> {
			if (attempts.getAndIncrement() == 0) {
				throw new RuntimeException("simulated consumer crash mid-settle");
			}
			Long orderId = inv.getArgument(1);
			orderStatus.put(orderId, OrderStatus.SETTLE);
			trades.add(Trade.builder()
				.orderId(orderId)
				.accountId(inv.getArgument(0))
				.quantity(1L)
				.orderType(Type.LIMIT_BUY)
				.price(inv.getArgument(3))
				.traderDate(LocalDateTime.now())
				.charge(0)
				.trade(true)
				.build());
			return null;
		}).when(self).settleUnderAccountLock(any(), any(), any(), any());

		StockPriceEventDto first = new StockPriceEventDto(
			1L, "005930", new BigDecimal("9900"), "evt-crash", Instant.parse("2026-12-01T02:40:00Z"));

		assertThatThrownBy(() -> listener.onPriceUpdated(first))
			.isInstanceOf(RuntimeException.class)
			.hasMessageContaining("simulated consumer crash");
		assertThat(trades).isEmpty();
		assertThat(orderStatus.get(400L)).isNotEqualTo(OrderStatus.SETTLE);

		listener.onPriceUpdated(first);
		assertThat(trades).hasSize(1);
		assertThat(orderStatus.get(400L)).isEqualTo(OrderStatus.SETTLE);
		verify(self, times(2)).settleUnderAccountLock(any(), any(), any(), any());

		listener.onPriceUpdated(first);
		verify(self, times(2)).settleUnderAccountLock(any(), any(), any(), any());
	}

	@Test
	@DisplayName("[mock] S7b′ P2: publish NACK/fail before SET → Redis unchanged; same price retries")
	void s7b_publishFail_redisUnchanged_samePriceRetries() {
		seedStock("005930", 1L);
		redisPrices.put("stockPrice::005930", "9999");
		doAnswer(inv -> {
			CorrelationData cd = inv.getArgument(3);
			cd.getFuture().complete(new CorrelationData.Confirm(false, "broker-nack"));
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));

		assertThat(wsClient.processPriceTick("005930", "10000")).isFalse();
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("9999");
		assertThat(published).isEmpty();
		verify(rabbitTemplate, times(3)).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));

		ackCapturingPublisher();
		assertThat(wsClient.processPriceTick("005930", "10000")).isTrue();
		assertThat(published).hasSize(1);
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("10000");
	}

	@Test
	@DisplayName("[mock] T1 retry then ACK → SET once; same eventId within tick")
	void t1_retryThenSuccess() {
		seedStock("005930", 1L);
		AtomicInteger attempts = new AtomicInteger();
		List<String> eventIds = new ArrayList<>();
		doAnswer(inv -> {
			StockPriceEventDto event = inv.getArgument(2);
			CorrelationData cd = inv.getArgument(3);
			eventIds.add(event.getEventId());
			published.add(event);
			if (attempts.incrementAndGet() < 3) {
				cd.getFuture().complete(new CorrelationData.Confirm(false, "transient"));
			} else {
				cd.getFuture().complete(new CorrelationData.Confirm(true, null));
			}
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));

		assertThat(wsClient.processPriceTick("005930", "10000")).isTrue();
		assertThat(attempts.get()).isEqualTo(3);
		assertThat(eventIds).containsOnly(eventIds.get(0));
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("10000");
	}

	@Test
	@DisplayName("[mock] T2 all retries fail → Redis unchanged")
	void t2_retryExhaust_redisUnchanged() {
		seedStock("005930", 1L);
		doAnswer(inv -> {
			CorrelationData cd = inv.getArgument(3);
			cd.getFuture().complete(new CorrelationData.Confirm(false, "always-nack"));
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));

		assertThat(wsClient.processPriceTick("005930", "10000")).isFalse();
		assertThat(redisPrices.containsKey("stockPrice::005930")).isFalse();
		verify(rabbitTemplate, times(3)).convertAndSend(
			any(String.class), any(String.class), any(StockPriceEventDto.class), any(CorrelationData.class));
	}

	@Test
	@DisplayName("[mock] T3 confirm timeout → fail closed; no SET")
	void t3_confirmTimeout_noSet() {
		seedStock("005930", 1L);
		publisher = new StockPriceEventPublisher(rabbitTemplate, 2, 40, 0);
		wsClient = new KoreaWebSocketClient(redisTemplate, stockRepository, publisher);
		doAnswer(inv -> null).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));

		assertThat(wsClient.processPriceTick("005930", "10000")).isFalse();
		assertThat(redisPrices.containsKey("stockPrice::005930")).isFalse();
		verify(rabbitTemplate, times(2)).convertAndSend(
			any(String.class), any(String.class), any(StockPriceEventDto.class), any(CorrelationData.class));
	}

	@Test
	@DisplayName("[mock] T4 ACK then SET → gate closed for same string")
	void t4_ackThenSet_gateClosed() {
		seedStock("005930", 1L);
		assertThat(wsClient.processPriceTick("005930", "10000")).isTrue();
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("10000");
		assertThat(wsClient.processPriceTick("005930", "10000")).isFalse();
		assertThat(published).hasSize(1);
	}

	@Test
	@DisplayName("[mock] T5 publish ok, SET fail → next tick new eventId; settle still 1")
	void t5_publishOkSetFail_nextTickNewEventId() {
		seedStock("005930", 1L);
		OrderFixture fx = prepareMatchingOrder(1L, 700L, 70L, "10000");
		AtomicBoolean failSetOnce = new AtomicBoolean(true);
		doAnswer(inv -> {
			String key = inv.getArgument(0);
			Object val = inv.getArgument(1);
			if (key.startsWith("stockPrice::") && failSetOnce.getAndSet(false)) {
				throw new RuntimeException("redis SET failed");
			}
			if (key.startsWith("stockPrice::")) {
				redisPrices.put(key, String.valueOf(val));
			}
			return null;
		}).when(valueOperations).set(any(), any(), any(Duration.class));

		assertThat(wsClient.processPriceTick("005930", "9900")).isFalse();
		assertThat(published).hasSize(1);
		assertThat(redisPrices.containsKey("stockPrice::005930")).isFalse();
		String firstEventId = published.get(0).getEventId();

		assertThat(wsClient.processPriceTick("005930", "9900")).isTrue();
		assertThat(published).hasSize(2);
		assertThat(published.get(1).getEventId()).isNotEqualTo(firstEventId);
		assertThat(redisPrices.get("stockPrice::005930")).isEqualTo("9900");

		listener.onPriceUpdated(published.get(0));
		listener.onPriceUpdated(published.get(1));
		assertThat(trades).hasSize(1);
		assertThat(orderStatus.get(fx.orderId)).isEqualTo(OrderStatus.SETTLE);
	}

	@Test
	@DisplayName("[mock] T6 dup publish two eventIds after P1 success → Trade still 1")
	void t6_dupTwoEventIds_tradeOne() {
		prepareMatchingOrder(1L, 800L, 80L, "10000");
		listener.onPriceUpdated(new StockPriceEventDto(
			1L, "005930", new BigDecimal("9900"), "evt-a", Instant.parse("2026-12-01T03:20:00Z")));
		// New eventId rematches; settle may be attempted again but ORDER_ALREADY_COMPLETED → Trade stays 1
		listener.onPriceUpdated(new StockPriceEventDto(
			1L, "005930", new BigDecimal("9900"), "evt-b", Instant.parse("2026-12-01T03:20:01Z")));

		assertThat(trades).hasSize(1);
		assertThat(orderStatus.get(800L)).isEqualTo(OrderStatus.SETTLE);
		verify(self, times(2)).settleUnderAccountLock(any(), any(), any(), any());
	}

	@Test
	@DisplayName("[mock] S8 final Trade count vs order status; Redis/DB consistency")
	void s8_tradeVsOrderStatus_redisConsistency() {
		prepareMatchingOrder(1L, 500L, 50L, "10000");
		OrderFixture unmet = prepareMatchingOrder(2L, 501L, 51L, "9000");

		when(completeOrderRedisCache.getOrders(2L)).thenReturn(List.of(unmet.dto));
		// Stage B: unmet LIMIT_BUY skips findAllById — no hydrate stub for 501.

		listener.onPriceUpdated(new StockPriceEventDto(
			1L, "A", new BigDecimal("9900"), "evt-s8a", Instant.parse("2026-12-01T02:50:00Z")));
		listener.onPriceUpdated(new StockPriceEventDto(
			2L, "B", new BigDecimal("9900"), "evt-s8b", Instant.parse("2026-12-01T02:50:01Z")));

		assertThat(trades).hasSize(1);
		assertThat(orderStatus.get(500L)).isEqualTo(OrderStatus.SETTLE);
		assertThat(orderStatus.getOrDefault(501L, OrderStatus.COMPLETED)).isEqualTo(OrderStatus.COMPLETED);
		assertThat(redisRemoved).extracting(OrderCacheDto::getOrderId).containsExactly(500L);
		assertThat(redisRemoved).extracting(OrderCacheDto::getOrderId).doesNotContain(501L);
		verify(orderRepository, times(1)).findAllById(List.of(500L));
		verify(orderRepository, never()).findAllById(List.of(501L));
		long settled = orderStatus.values().stream().filter(s -> s == OrderStatus.SETTLE).count();
		assertThat(trades).hasSize((int)settled);
	}

	@Test
	@DisplayName("[mock] S9 GATE: unmet limit → Trade 0")
	void s9_unmetLimit_tradeZero() {
		prepareMatchingOrder(1L, 600L, 60L, "10000");
		listener.onPriceUpdated(new StockPriceEventDto(
			1L, "005930", new BigDecimal("10100"), "evt-unmet", Instant.parse("2026-12-01T03:00:00Z")));

		assertThat(trades).isEmpty();
		assertThat(orderStatus.getOrDefault(600L, OrderStatus.COMPLETED)).isEqualTo(OrderStatus.COMPLETED);
		verify(self, never()).settleUnderAccountLock(any(), any(), any(), any());
		verify(completeOrderRedisCache, never()).remove(any());
	}

	private void ackCapturingPublisher() {
		// lenient: consumer-only cases never touch RabbitTemplate
		lenient().doAnswer(inv -> {
			StockPriceEventDto event = inv.getArgument(2);
			CorrelationData cd = inv.getArgument(3);
			published.add(event);
			cd.getFuture().complete(new CorrelationData.Confirm(true, null));
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));
	}

	private void seedStock(String code, long stockId) {
		stockCodeToId.put("stockCode:" + code, stockId);
	}

	private OrderFixture prepareMatchingOrder(long stockId, long orderId, long accountId, String limit) {
		String code = "C" + stockId;
		Account account = Account.builder()
			.id(accountId)
			.currentBalance(new BigDecimal("1000000"))
			.initialBalance(new BigDecimal("1000000"))
			.build();
		Stock stock = Stock.builder().id(stockId).stockCode(code).stockName("n" + stockId).build();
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
		OrderCacheDto dto = OrderCacheDto.from(order);
		orderStatus.put(orderId, OrderStatus.COMPLETED);

		lenient().when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(dto));
		lenient().when(orderRepository.findAllById(List.of(orderId))).thenReturn(List.of(order));
		lenient().when(orderRepository.findAccountIdByOrderId(orderId)).thenReturn(Optional.of(accountId));

		return new OrderFixture(stockId, orderId, accountId, code, stock, order, dto);
	}

	private record OrderFixture(
		long stockId,
		long orderId,
		long accountId,
		String code,
		Stock stock,
		Order order,
		OrderCacheDto dto) {
	}
}
