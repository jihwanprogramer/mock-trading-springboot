package com.example.mockstalk.domain.trade;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.example.mockstalk.common.scheduled.scheduler;
import com.example.mockstalk.common.websocket.KoreaWebSocketClient;
import com.example.mockstalk.domain.account.entity.Account;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.holdings.repository.HoldingsRepository;
import com.example.mockstalk.domain.order.cache.CompleteOrderRedisCache;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.stock.entity.StockStatus;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.trade.service.TradeService;
import com.example.mockstalk.domain.trade.timing.EventSettleTimingProbe;
import com.example.mockstalk.domain.user.entity.User;
import com.example.mockstalk.domain.user.entity.UserRole;
import com.example.mockstalk.domain.user.repository.UserRepository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/**
 * Stage 4 — real price-event → SETTLE E2E (Testcontainers MySQL/Redis/Rabbit).
 * <p>
 * Measures overall wall + segments A/B/C via {@link EventSettleTimingProbe}.
 * This is <strong>not</strong> {@code parallelBench}/{@code bench.settle}.
 */
@Tag("account-lock-it")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("account-lock-it")
@Testcontainers(disabledWithoutDocker = true)
class PriceEventSettleE2EIT {

	private static final BigDecimal MATCH_LIMIT = new BigDecimal("10000");
	private static final BigDecimal UNMET_LIMIT = new BigDecimal("9000");
	private static final String TICK_PRICE = "9900";

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_e2e_it")
		.withUsername("it")
		.withPassword("it");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7"))
		.withExposedPorts(6379);

	@Container
	static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:3-management"));

	@DynamicPropertySource
	static void registerProps(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
		registry.add("spring.datasource.username", MYSQL::getUsername);
		registry.add("spring.datasource.password", MYSQL::getPassword);
		registry.add("spring.data.redis.host", REDIS::getHost);
		registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379).toString());
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
		registry.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
		registry.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
		registry.add("spring.rabbitmq.ssl.enabled", () -> "false");
		registry.add("DB_HOST", MYSQL::getHost);
		registry.add("DB_PORT", MYSQL::getFirstMappedPort);
		registry.add("DB_NAME", MYSQL::getDatabaseName);
		registry.add("DB_USERNAME", MYSQL::getUsername);
		registry.add("DB_PASSWORD", MYSQL::getPassword);
		registry.add("REDIS_HOST", REDIS::getHost);
		registry.add("REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
		registry.add("RABBITMQ_HOST", RABBIT::getHost);
		registry.add("RABBITMQ_PORT", RABBIT::getAmqpPort);
		registry.add("RABBITMQ_USERNAME", RABBIT::getAdminUsername);
		registry.add("RABBITMQ_PASSWORD", RABBIT::getAdminPassword);
		registry.add("JWT_SECRET", () -> "cGFyYWxsZWwtYmVuY2gtand0LXNlY3JldC1rZXktMzJiISE=");
		registry.add("ACCOUNT_JWT_SECRET", () -> "cGFyYWxsZWwtYmVuY2gtYWNjdC1qd3Qtc2VjcmV0LTMyYiE=");
	}

	@MockitoBean
	private scheduler schedulerBean;

	@Autowired
	private KoreaWebSocketClient koreaWebSocketClient;
	@Autowired
	private TradeService tradeService;
	@Autowired
	private OrderRepository orderRepository;
	@Autowired
	private TradeRepository tradeRepository;
	@Autowired
	private AccountRepository accountRepository;
	@Autowired
	private HoldingsRepository holdingsRepository;
	@Autowired
	private UserRepository userRepository;
	@Autowired
	private StockRepository stockRepository;
	@Autowired
	private CompleteOrderRedisCache completeOrderRedisCache;
	@Autowired
	private RedisTemplate<String, Object> redisTemplate;
	@PersistenceContext
	private EntityManager entityManager;

	@BeforeEach
	void setUp() {
		EventSettleTimingProbe.disable();
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		accountRepository.deleteAll();
		stockRepository.deleteAll();
		userRepository.deleteAll();
		entityManager.clear();
	}

	@AfterEach
	void tearDown() {
		EventSettleTimingProbe.disable();
	}

	@Test
	@DisplayName("Stage4 E2E: multi-pending / one match — overall + A/B/C timings; integrity")
	void e2e_multiPendingOneMatch_timingsAndIntegrity() throws Exception {
		Seed seed = seedStockWithOrders(1, 4); // 1 matching LIMIT_BUY @10000 + 4 unmet @9000
		seedRedisMapping(seed.stock);
		clearStockPrice(seed.stock.getStockCode());
		for (Order order : seed.orders) {
			completeOrderRedisCache.add(order);
		}
		assertThat(completeOrderRedisCache.getOrders(seed.stock.getId())).hasSize(5);

		EventSettleTimingProbe.enable();
		long overallStartNs = System.nanoTime();
		assertThat(koreaWebSocketClient.processPriceTick(seed.stock.getStockCode(), TICK_PRICE)).isTrue();
		awaitAllSettled(seed.matchingOrderIds, 45_000L);
		long overallMs = (System.nanoTime() - overallStartNs) / 1_000_000L;

		EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(seed.stock.getId());
		assertThat(sample).isNotNull();
		assertThat(sample.eventId).isNotBlank();
		assertThat(sample.cachedCount).isEqualTo(5);
		assertThat(sample.candidateCount).isEqualTo(1);
		assertThat(sample.settledCount).isEqualTo(1);
		assertThat(sample.segmentANanos).isPositive();
		assertThat(sample.segmentBNanos).isPositive();
		assertThat(sample.segmentCNanos).isPositive();

		assertThat(tradeRepository.count()).isEqualTo(1);
		assertThat(orderRepository.findById(seed.matchingOrderIds.get(0)).orElseThrow().getOrderStatus())
			.isEqualTo(OrderStatus.SETTLE);
		for (Order unmet : seed.unmetOrders) {
			assertThat(orderRepository.findById(unmet.getId()).orElseThrow().getOrderStatus())
				.isEqualTo(OrderStatus.COMPLETED);
		}
		assertThat(countDuplicateTradeOrders()).isZero();
		assertThat(redisTemplate.opsForValue().get("stockPrice::" + seed.stock.getStockCode()))
			.isEqualTo(TICK_PRICE);

		System.out.printf(
			"Stage4 E2E sample: overallMs=%d A_ms=%d B_ms=%d C_ms=%d cached=%d candidates=%d settled=%d eventId=%s%n",
			overallMs, sample.segmentAMs(), sample.segmentBMs(), sample.segmentCMs(),
			sample.cachedCount, sample.candidateCount, sample.settledCount, sample.eventId);
	}

	@Test
	@DisplayName("Stage4 E2E: N change ticks — report avg overall/A/B/C (not bench.settle)")
	void e2e_repeatedTicks_reportAverageTimings() throws Exception {
		int ticks = 8;
		List<Long> overallMsList = new ArrayList<>();
		List<Long> aMs = new ArrayList<>();
		List<Long> bMs = new ArrayList<>();
		List<Long> cMs = new ArrayList<>();

		for (int i = 0; i < ticks; i++) {
			Seed seed = seedStockWithOrders(1, 3);
			seedRedisMapping(seed.stock);
			clearStockPrice(seed.stock.getStockCode());
			for (Order order : seed.orders) {
				completeOrderRedisCache.add(order);
			}

			EventSettleTimingProbe.enable();
			long overallStartNs = System.nanoTime();
			String tick = Integer.toString(9_900 - i); // always ≤ 10000 match; unique vs prior SET
			assertThat(koreaWebSocketClient.processPriceTick(seed.stock.getStockCode(), tick)).isTrue();
			awaitAllSettled(seed.matchingOrderIds, 45_000L);
			overallMsList.add((System.nanoTime() - overallStartNs) / 1_000_000L);

			EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(seed.stock.getId());
			assertThat(sample).isNotNull();
			assertThat(sample.candidateCount).isEqualTo(1);
			assertThat(sample.settledCount).isEqualTo(1);
			aMs.add(sample.segmentAMs());
			bMs.add(sample.segmentBMs());
			cMs.add(sample.segmentCMs());
			EventSettleTimingProbe.disable();

			assertThat(tradeRepository.countByOrderId(seed.matchingOrderIds.get(0))).isEqualTo(1);
		}

		System.out.printf(
			"Stage4 E2E averages (n=%d): overallMs=%.1f A_ms=%.1f B_ms=%.1f C_ms=%.1f | max overall=%d A=%d B=%d C=%d%n",
			ticks,
			avg(overallMsList), avg(aMs), avg(bMs), avg(cMs),
			max(overallMsList), max(aMs), max(bMs), max(cMs));
		assertThat(countDuplicateTradeOrders()).isZero();
	}

	@Test
	@DisplayName("Stage4 integrity: same-price tick → no publish; unmet → Trade 0; dup eventId → Trade 1")
	void e2e_integrity_samePrice_unmet_dupEventId() throws Exception {
		Seed seed = seedStockWithOrders(1, 0);
		seedRedisMapping(seed.stock);
		clearStockPrice(seed.stock.getStockCode());
		completeOrderRedisCache.add(seed.orders.get(0));

		assertThat(koreaWebSocketClient.processPriceTick(seed.stock.getStockCode(), TICK_PRICE)).isTrue();
		awaitAllSettled(seed.matchingOrderIds, 45_000L);
		assertThat(tradeRepository.count()).isEqualTo(1);
		String priced = String.valueOf(redisTemplate.opsForValue().get("stockPrice::" + seed.stock.getStockCode()));
		assertThat(priced).isEqualTo(TICK_PRICE);

		// Same price: TTL only, no second publish/settle (P2 change-gate)
		assertThat(koreaWebSocketClient.processPriceTick(seed.stock.getStockCode(), TICK_PRICE)).isFalse();
		TimeUnit.MILLISECONDS.sleep(500);
		assertThat(tradeRepository.count()).isEqualTo(1);

		// Unmet limit path — publish+SET happens, Stage B finds 0 candidates, no Trade
		Seed unmetOnly = seedStockWithOrders(0, 2);
		seedRedisMapping(unmetOnly.stock);
		clearStockPrice(unmetOnly.stock.getStockCode());
		for (Order o : unmetOnly.orders) {
			completeOrderRedisCache.add(o);
		}
		EventSettleTimingProbe.enable();
		assertThat(koreaWebSocketClient.processPriceTick(unmetOnly.stock.getStockCode(), TICK_PRICE)).isTrue();
		TimeUnit.SECONDS.sleep(2);
		EventSettleTimingProbe.Sample unmetSample = EventSettleTimingProbe.sample(unmetOnly.stock.getId());
		assertThat(unmetSample).isNotNull();
		assertThat(unmetSample.candidateCount).isZero();
		assertThat(unmetSample.settledCount).isZero();
		assertThat(tradeRepository.countByOrderId(unmetOnly.unmetOrders.get(0).getId())).isZero();
		assertThat(orderRepository.findById(unmetOnly.unmetOrders.get(0).getId()).orElseThrow().getOrderStatus())
			.isEqualTo(OrderStatus.COMPLETED);
		EventSettleTimingProbe.disable();

		// P1 dup eventId after SETTLE: second delivery must not add Trade (UK/status already set)
		long tradesBefore = tradeRepository.count();
		StockPriceEventDto first = new StockPriceEventDto(
			seed.stock.getId(), seed.stock.getStockCode(), new BigDecimal(TICK_PRICE),
			"e2e-dup-evt", Instant.parse("2026-12-01T07:00:00Z"));
		tradeService.onPriceUpdated(first);
		tradeService.onPriceUpdated(first);
		assertThat(tradeRepository.count()).isEqualTo(tradesBefore);
		assertThat(countDuplicateTradeOrders()).isZero();
	}

	private void seedRedisMapping(Stock stock) {
		redisTemplate.opsForValue().set("stockCode:" + stock.getStockCode(), stock.getId());
	}

	private void clearStockPrice(String code) {
		redisTemplate.delete("stockPrice::" + code);
	}

	private void awaitAllSettled(List<Long> orderIds, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			boolean all = true;
			for (Long id : orderIds) {
				boolean ok = tradeRepository.countByOrderId(id) >= 1
					&& orderRepository.findById(id).map(o -> o.getOrderStatus() == OrderStatus.SETTLE).orElse(false);
				if (!ok) {
					all = false;
					break;
				}
			}
			if (all) {
				return;
			}
			TimeUnit.MILLISECONDS.sleep(50);
		}
		throw new AssertionError("timed out waiting for SETTLE; orders=" + orderIds
			+ " trades=" + tradeRepository.count());
	}

	/**
	 * @param matchingCount LIMIT_BUY @10000 (matches tick 9900)
	 * @param unmetCount    LIMIT_BUY @9000 (does not match 9900)
	 */
	private Seed seedStockWithOrders(int matchingCount, int unmetCount) {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("e2e-" + suffix + "@example.com")
			.password("pw")
			.nickname("e2e-" + suffix)
			.walletAddress("wallet-e2e-" + suffix)
			.userRole(UserRole.USER)
			.build());
		Stock stock = stockRepository.save(Stock.builder()
			.stockName("E2E " + suffix)
			.stockCode("E" + suffix)
			.stockStatus(StockStatus.ACTIVE)
			.build());
		int total = matchingCount + unmetCount;
		BigDecimal bal = MATCH_LIMIT.multiply(BigDecimal.valueOf(Math.max(total, 1) + 50L));
		Account account = accountRepository.save(Account.builder()
			.accountName("e2e-acct")
			.password("pw")
			.initialBalance(bal)
			.currentBalance(bal)
			.isActive(true)
			.user(user)
			.build());

		List<Order> all = new ArrayList<>();
		List<Long> matchingIds = new ArrayList<>();
		List<Order> unmet = new ArrayList<>();
		for (int i = 0; i < matchingCount; i++) {
			Order o = orderRepository.save(Order.builder()
				.account(account)
				.stock(stock)
				.quantity(1L)
				.price(MATCH_LIMIT)
				.totalPrice(MATCH_LIMIT)
				.type(Type.LIMIT_BUY)
				.orderStatus(OrderStatus.COMPLETED)
				.build());
			all.add(o);
			matchingIds.add(o.getId());
		}
		for (int i = 0; i < unmetCount; i++) {
			Order o = orderRepository.save(Order.builder()
				.account(account)
				.stock(stock)
				.quantity(1L)
				.price(UNMET_LIMIT)
				.totalPrice(UNMET_LIMIT)
				.type(Type.LIMIT_BUY)
				.orderStatus(OrderStatus.COMPLETED)
				.build());
			all.add(o);
			unmet.add(o);
		}
		return new Seed(stock, account, all, matchingIds, unmet);
	}

	private long countDuplicateTradeOrders() {
		return entityManager.createQuery(
				"select t.orderId from Trade t group by t.orderId having count(t) > 1", Long.class)
			.getResultList()
			.size();
	}

	private static double avg(List<Long> values) {
		return values.stream().mapToLong(Long::longValue).average().orElse(0);
	}

	private static long max(List<Long> values) {
		return values.stream().mapToLong(Long::longValue).max().orElse(0);
	}

	private record Seed(
		Stock stock,
		Account account,
		List<Order> orders,
		List<Long> matchingOrderIds,
		List<Order> unmetOrders) {
	}
}
