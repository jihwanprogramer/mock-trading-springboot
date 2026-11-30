package com.example.mockstalk.domain.trade.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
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
import com.example.mockstalk.domain.stock.entity.StockStatus;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.user.entity.User;
import com.example.mockstalk.domain.user.entity.UserRole;
import com.example.mockstalk.domain.user.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;

/**
 * Test-only RabbitMQ <strong>consumer</strong> parallel settlement benchmark.
 * <p>
 * Model: one AMQP message = one orderId on test-only {@code bench.settle} queue
 * (NOT production {@code stock.price} sequential settle).
 * </p>
 */
@Slf4j
@Tag("parallel-benchmark")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("parallel-bench")
@Testcontainers(disabledWithoutDocker = true)
@Import(ParallelSettlementTestConfig.class)
class ParallelSettlementBenchmarkIT {

	private static final BigDecimal SETTLE_PRICE = new BigDecimal("10000");
	private static final long SETTLE_TIMEOUT_MS_PER_ORDER = 2_000L;
	private static final long SETTLE_TIMEOUT_FLOOR_MS = 120_000L;

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_bench")
		.withUsername("bench")
		.withPassword("bench");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7"))
		.withExposedPorts(6379);

	@Container
	static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:3-management"));

	@Container
	static final GenericContainer<?> PUSHGATEWAY = new GenericContainer<>(
		DockerImageName.parse("prom/pushgateway:v1.9.0"))
		.withExposedPorts(9091);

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
		// Prefer host Pushgateway (compose observability) when set, so Grafana/Prometheus can scrape.
		String hostPushgateway = firstNonBlank(
			System.getenv("BENCH_PUSHGATEWAY_URL"),
			System.getProperty("bench.pushgateway.url"));
		if (hostPushgateway != null) {
			registry.add("bench.pushgateway.url", () -> hostPushgateway);
		} else {
			registry.add("bench.pushgateway.url",
				() -> "http://" + PUSHGATEWAY.getHost() + ":" + PUSHGATEWAY.getMappedPort(9091));
		}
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

	/** Prevents Hantu token + KoreaWebSocketClient.connect() on context start. */
	@MockitoBean
	private scheduler schedulerBean;

	@Autowired
	private ParallelSettlementConsumer consumer;
	@Autowired
	private CompleteOrderRedisCache completeOrderRedisCache;
	@Autowired
	private OrderRepository orderRepository;
	@Autowired
	private TradeRepository tradeRepository;
	@Autowired
	private AccountRepository accountRepository;
	@Autowired
	private UserRepository userRepository;
	@Autowired
	private StockRepository stockRepository;
	@Autowired
	private HoldingsRepository holdingsRepository;
	@Autowired
	private RedisTemplate<String, Object> redisTemplate;
	@Autowired
	private RabbitTemplate rabbitTemplate;
	@Autowired
	private ConnectionFactory connectionFactory;
	@Autowired
	private AmqpAdmin amqpAdmin;
	@Autowired
	private ObjectMapper objectMapper;

	@Value("${bench.pushgateway.url:}")
	private String pushgatewayUrl;

	@PersistenceContext
	private EntityManager entityManager;

	private int orderCount;
	private int repeats;
	private int accountCount;
	private String runId;
	private List<Integer> rabbitConsumerCounts;
	private BenchPushgatewayReporter pusher;

	@BeforeEach
	void readSystemProperties() {
		String rawOrderCount = System.getProperty("orderCount", "1000");
		try {
			orderCount = Integer.parseInt(rawOrderCount);
		} catch (NumberFormatException e) {
			fail("orderCount must be a positive integer, got: " + rawOrderCount);
		}
		if (orderCount < 1) {
			fail("orderCount must be a positive integer (>=1), got: " + orderCount);
		}
		repeats = Integer.parseInt(System.getProperty("bench.repeats", "3"));
		if (repeats < 1) {
			fail("bench.repeats must be >= 1");
		}
		accountCount = Integer.parseInt(System.getProperty("bench.accounts", "1"));
		if (accountCount < 1) {
			fail("bench.accounts must be >= 1");
		}
		if (accountCount > orderCount) {
			fail("bench.accounts (" + accountCount + ") cannot exceed orderCount (" + orderCount + ")");
		}
		runId = System.getProperty("bench.runId", "local");
		rabbitConsumerCounts = Arrays.stream(System.getProperty("bench.consumers", "1,2,4,8").split(","))
			.map(String::trim)
			.filter(s -> !s.isEmpty())
			.map(Integer::parseInt)
			.collect(Collectors.toList());
		if (rabbitConsumerCounts.isEmpty()) {
			fail("bench.consumers list required");
		}
		for (int c : rabbitConsumerCounts) {
			if (c < 1) {
				fail("each rabbit consumer count must be >= 1, got: " + c);
			}
		}
		pusher = new BenchPushgatewayReporter(pushgatewayUrl, runId, accountCount);
		log.info("Pushgateway url={} configured={} runId={} accounts={}",
			pushgatewayUrl, pusher.isConfigured(), runId, accountCount);
	}

	@Test
	@DisplayName("Rabbit Consumer 1/2/4/8 per-order fan-out — integrity + measured metrics")
	void parallelSettlementBenchmark() throws Exception {
		List<ParallelSettlementMetrics> all = new ArrayList<>();

		for (int rabbitConsumers : rabbitConsumerCounts) {
			for (int repeat = 1; repeat <= repeats; repeat++) {
				log.info("=== Rabbit Consumer={} repeat={}/{} orderCount={} accounts={} runId={} ===",
					rabbitConsumers, repeat, repeats, orderCount, accountCount, runId);
				ParallelSettlementMetrics metrics = runOnce(rabbitConsumers, repeat);
				all.add(metrics);
				log.info("RESULT {}", metrics.toSummaryLine());

				assertEquals(orderCount, metrics.getSettledDbCount(),
					"all orders must reach SETTLE (rabbitConsumers=" + rabbitConsumers + " repeat=" + repeat + ")");
				assertEquals(0L, metrics.getDuplicateTradeOrders(), "no duplicate trades per orderId");
				assertEquals(0L, metrics.getRedisLeftover(), "no Redis completeOrders leftovers");
				assertEquals(0L, metrics.getQueueLeftover(), "bench.settle queue must be empty");
				assertEquals(orderCount, metrics.getTradeRowCount(), "one trade row per order");
			}
		}

		for (ParallelSettlementMetrics m : all) {
			assertEquals(orderCount, m.getSettledDbCount());
			assertEquals(0L, m.getDuplicateTradeOrders());
			assertEquals(0L, m.getRedisLeftover());
			assertEquals(0L, m.getQueueLeftover());
		}

		Path reportDir = Path.of("build", "reports", "parallel-settlement");
		Path written = ParallelSettlementReportWriter.write(all, reportDir, runId, accountCount);
		log.info("Wrote measurement report (new file, prior reports kept): {}", written.toAbsolutePath());
	}

	private ParallelSettlementMetrics runOnce(int rabbitConsumers, int repeatIndex) throws Exception {
		wipeData();
		purgeBenchQueue();

		long setupStart = System.nanoTime();
		Fixture fixture = seedOrders(orderCount);
		publishSettleMessages(fixture);
		long setupMillis = (System.nanoTime() - setupStart) / 1_000_000L;

		ParallelSettlementMetrics metrics = new ParallelSettlementMetrics();
		Map<Long, OrderCacheDto> redisDtos = new ConcurrentHashMap<>(fixture.redisDtos);

		SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
		container.setQueueNames(ParallelSettlementRabbitConfig.QUEUE);
		container.setConcurrentConsumers(rabbitConsumers);
		container.setMaxConcurrentConsumers(rabbitConsumers);
		container.setPrefetchCount(1);
		container.setAcknowledgeMode(AcknowledgeMode.AUTO);
		container.setDefaultRequeueRejected(false);
		container.setMessageListener((Message message) -> {
			try {
				BenchSettleMessage payload = objectMapper.readValue(message.getBody(), BenchSettleMessage.class);
				consumer.onBenchSettleMessage(payload, redisDtos, metrics);
			} catch (Exception e) {
				metrics.recordFailure(e.toString());
				log.warn("message parse/handle error: {}", e.toString());
			}
		});

		long settleStart = System.nanoTime();
		container.start();
		try {
			long timeoutMs = Math.max(SETTLE_TIMEOUT_FLOOR_MS, SETTLE_TIMEOUT_MS_PER_ORDER * (long)orderCount);
			boolean completed = awaitSettled(orderCount, timeoutMs, rabbitConsumers, repeatIndex, metrics,
				setupMillis);
			assertTrue(completed, "timed out waiting for SETTLE count=" + orderCount
				+ " (last=" + countSettled() + ")");
		} finally {
			container.stop();
			container.shutdown();
		}
		long settleMillis = (System.nanoTime() - settleStart) / 1_000_000L;

		long settledDb = countSettled();
		long tradeRows = tradeRepository.count();
		long dupOrders = countDuplicateTradeOrders();
		long redisLeft = redisLeftover(fixture.stock.getId());
		long queueLeft = benchQueueDepth();

		metrics.finalizeTimingAndDerived(rabbitConsumers, repeatIndex, orderCount, setupMillis, settleMillis,
			settledDb, tradeRows, dupOrders, redisLeft, queueLeft);
		pusher.push(metrics, queueLeft);
		return metrics;
	}

	private void publishSettleMessages(Fixture fixture) throws InterruptedException {
		for (Long orderId : fixture.orderIds) {
			BenchSettleMessage msg = new BenchSettleMessage(orderId, fixture.stock.getId(), SETTLE_PRICE);
			rabbitTemplate.convertAndSend(
				ParallelSettlementRabbitConfig.EXCHANGE,
				ParallelSettlementRabbitConfig.ROUTING_KEY,
				msg);
		}
		assertEquals(orderCount, fixture.orderIds.size());
		// Queue depth can lag briefly behind convertAndSend returns; wait before asserting.
		long depth = -1L;
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (System.nanoTime() < deadline) {
			depth = benchQueueDepth();
			if (depth == orderCount) {
				break;
			}
			Thread.sleep(50);
		}
		assertEquals((long)orderCount, depth, "published message count must equal orderCount");
	}

	private Fixture seedOrders(int count) {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("bench-" + suffix + "@example.com")
			.password("pw")
			.nickname("bench-" + suffix)
			.walletAddress("wallet-" + suffix)
			.userRole(UserRole.USER)
			.build());

		Stock stock = stockRepository.save(Stock.builder()
			.stockName("Bench Stock " + suffix)
			.stockCode("B" + suffix)
			.stockStatus(StockStatus.ACTIVE)
			.build());

		// Spread orders across accountCount accounts (multi-account mode when accounts>1).
		List<Account> accounts = new ArrayList<>(accountCount);
		int base = count / accountCount;
		int rem = count % accountCount;
		for (int a = 0; a < accountCount; a++) {
			int ordersForAccount = base + (a < rem ? 1 : 0);
			BigDecimal balance = SETTLE_PRICE.multiply(BigDecimal.valueOf(ordersForAccount + 10L));
			accounts.add(accountRepository.save(Account.builder()
				.accountName("bench-acct-" + a)
				.password("pw")
				.initialBalance(balance)
				.currentBalance(balance)
				.isActive(true)
				.user(user)
				.build()));
		}

		List<Long> orderIds = new ArrayList<>(count);
		int accountIdx = 0;
		int placedOnCurrent = 0;
		int quota = base + (0 < rem ? 1 : 0);
		for (int i = 0; i < count; i++) {
			if (placedOnCurrent >= quota && accountIdx + 1 < accountCount) {
				accountIdx++;
				placedOnCurrent = 0;
				quota = base + (accountIdx < rem ? 1 : 0);
			}
			Account account = accounts.get(accountIdx);
			Order order = orderRepository.save(Order.builder()
				.account(account)
				.stock(stock)
				.quantity(1L)
				.price(SETTLE_PRICE)
				.totalPrice(SETTLE_PRICE)
				.type(Type.LIMIT_BUY)
				.orderStatus(OrderStatus.COMPLETED)
				.build());
			completeOrderRedisCache.add(order);
			orderIds.add(order.getId());
			placedOnCurrent++;
		}
		Map<Long, OrderCacheDto> redisDtos = completeOrderRedisCache.getOrders(stock.getId()).stream()
			.collect(Collectors.toMap(OrderCacheDto::getOrderId, Function.identity(), (a, b) -> a));
		assertEquals(count, redisDtos.size(), "Redis seed size must equal orderCount");
		return new Fixture(stock, orderIds, redisDtos);
	}

	private void wipeData() {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		accountRepository.deleteAll();
		stockRepository.deleteAll();
		userRepository.deleteAll();
		var keys = redisTemplate.keys("completeOrders:*");
		if (keys != null && !keys.isEmpty()) {
			redisTemplate.delete(keys);
		}
		entityManager.clear();
	}

	private void purgeBenchQueue() {
		amqpAdmin.purgeQueue(ParallelSettlementRabbitConfig.QUEUE, false);
	}

	private long benchQueueDepth() {
		QueueInformation info = amqpAdmin.getQueueInfo(ParallelSettlementRabbitConfig.QUEUE);
		return info == null ? -1L : info.getMessageCount();
	}

	private boolean awaitSettled(int expected, long timeoutMs, int rabbitConsumers, int repeat,
		ParallelSettlementMetrics metrics, long setupMillis) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
		long lastPush = 0L;
		while (System.nanoTime() < deadline) {
			long settled = countSettled();
			long now = System.currentTimeMillis();
			if (now - lastPush > 1000L) {
				pusher.pushLive(rabbitConsumers, orderCount, repeat, settled, metrics.getFailures(),
					metrics.getLockAcquireFailures(), metrics.liveAvgLatencyMillis(), benchQueueDepth(),
					setupMillis);
				lastPush = now;
			}
			if (settled >= expected) {
				return true;
			}
			Thread.sleep(50);
		}
		return countSettled() >= expected;
	}

	private long countSettled() {
		return orderRepository.findAll().stream()
			.filter(o -> o.getOrderStatus() == OrderStatus.SETTLE)
			.count();
	}

	private long countDuplicateTradeOrders() {
		List<Long> dups = entityManager.createQuery(
				"select t.orderId from Trade t group by t.orderId having count(t) > 1", Long.class)
			.getResultList();
		return dups.size();
	}

	private long redisLeftover(Long stockId) {
		Long size = redisTemplate.opsForList().size("completeOrders:" + stockId);
		return size == null ? 0L : size;
	}

	private static String firstNonBlank(String... values) {
		if (values == null) {
			return null;
		}
		for (String value : values) {
			if (value != null && !value.isBlank()) {
				return value.trim();
			}
		}
		return null;
	}

	private record Fixture(Stock stock, List<Long> orderIds, Map<Long, OrderCacheDto> redisDtos) {
	}
}
