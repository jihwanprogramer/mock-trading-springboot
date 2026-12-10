package com.example.mockstalk.domain.trade.compare;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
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
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.trade.service.TradeService;
import com.example.mockstalk.domain.trade.timing.EventSettleTimingProbe;
import com.example.mockstalk.domain.user.entity.User;
import com.example.mockstalk.domain.user.entity.UserRole;
import com.example.mockstalk.domain.user.repository.UserRepository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;

/**
 * Portfolio comparison: legacy 1s full-scan Scheduler vs Rabbit {@code stock.price} path.
 * <p>
 * Does <strong>not</strong> modify P1/P2, distributed lock, or settle integrity logic.
 * Scheduler side uses {@link LegacySettleSchedulerReplica} only.
 * <p>
 * Results: {@code build/reports/scheduler-vs-rabbit/}.
 */
@Tag("account-lock-it")
@Tag("scheduler-vs-rabbit")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("account-lock-it")
@Testcontainers(disabledWithoutDocker = true)
class SchedulerVsRabbitComparisonIT {

	private static final BigDecimal MATCH_LIMIT = new BigDecimal("10000");
	private static final String MATCH_TICK = "9900";
	private static final String IDLE_TICK = "11000"; // above LIMIT_BUY → no settle
	private static final int REPEATS = Integer.getInteger("compare.repeats", 3);
	private static final long IDLE_SECONDS = Long.getLong("compare.idleSeconds", 60L);
	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	private static final DateTimeFormatter TS =
		DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(SEOUL);

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_sched_cmp")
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
		registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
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
	@Autowired
	private EntityManagerFactory entityManagerFactory;
	@PersistenceContext
	private EntityManager entityManager;

	private final List<ComparisonMetrics> allResults = new ArrayList<>();
	private LegacySettleSchedulerReplica schedulerReplica;
	private Path reportDir;
	private String runStamp;

	@BeforeEach
	void setUp() throws Exception {
		EventSettleTimingProbe.disable();
		// Do not call TradeService.clearAppliedPriceEvents (package-private test helper).
		// Each wipe creates new stock ids, so the in-memory last-applied map cannot false-skip.
		wipeDb();
		schedulerReplica = new LegacySettleSchedulerReplica(orderRepository, redisTemplate, tradeService);
		runStamp = TS.format(Instant.now()).replace(':', '-');
		reportDir = Path.of("build", "reports", "scheduler-vs-rabbit");
		Files.createDirectories(reportDir);
	}

	@AfterEach
	void tearDown() {
		EventSettleTimingProbe.disable();
	}

	@Test
	@DisplayName("Scheduler vs Rabbit comparative validation (all scenarios, ≥3 repeats)")
	void runAllScenarios() throws Exception {
		System.out.printf(
			"COMPARE_START headExpect=81d3b8f7 repeats=%d idleSeconds=%d stamp=%s Asia/Seoul%n",
			REPEATS, IDLE_SECONDS, runStamp);

		scenario1_idleNoPriceChange();
		scenario2_samePriceRepeated();
		scenario3_scopedStockChange(100);
		scenario3_scopedStockChange(1000);
		scenario4_priceChangeToSettleLatency();

		writeReports();
		assertThat(allResults).isNotEmpty();
		assertThat(allResults.stream().mapToLong(r -> r.duplicateSettles).sum()).isZero();
		System.out.printf("COMPARE_DONE results=%d dir=%s%n", allResults.size(), reportDir.toAbsolutePath());
	}

	/** Goal 1: idle prices → Scheduler keeps full-scanning; Rabbit does not. */
	private void scenario1_idleNoPriceChange() throws Exception {
		String scenario = "S1_idle_" + IDLE_SECONDS + "s";
		for (int r = 1; r <= REPEATS; r++) {
			wipeDb();
			MultiSeed seed = seedStocks(10, 5, false); // 10 stocks × 5 pending, no match at IDLE_TICK
			seedAllRedisPrices(seed, IDLE_TICK);
			warmRabbitCache(seed);

			// --- Scheduler ---
			schedulerReplica.resetCounters();
			Statistics stats = stats();
			stats.clear();
			long start = System.nanoTime();
			long deadline = System.currentTimeMillis() + IDLE_SECONDS * 1000L;
			while (System.currentTimeMillis() < deadline) {
				schedulerReplica.tick();
				long sleep = Math.min(LegacySettleSchedulerReplica.INTERVAL_MS,
					Math.max(0L, deadline - System.currentTimeMillis()));
				if (sleep > 0) {
					TimeUnit.MILLISECONDS.sleep(sleep);
				}
			}
			long wallMs = (System.nanoTime() - start) / 1_000_000L;
			record(new ComparisonMetrics(
				scenario, "SCHEDULER", r, wallMs,
				stats.getQueryExecutionCount(),
				schedulerReplica.getFullScanSelectCount(),
				schedulerReplica.getOrdersExamined(),
				0L,
				schedulerReplica.getSettleSuccess(),
				countDuplicateTradeOrders(),
				null, null, null,
				Map.of(
					"ticks", schedulerReplica.getTickCount(),
					"redisPriceGets", schedulerReplica.getRedisPriceGets(),
					"pendingOrders", seed.totalOrders,
					"stocks", seed.stocks.size())));

			// --- Rabbit ---
			wipeTradesAndResettlePending(seed);
			warmRabbitCache(seed);
			seedAllRedisPrices(seed, IDLE_TICK); // gate already set — no further change
			stats.clear();
			long pub = 0;
			start = System.nanoTime();
			deadline = System.currentTimeMillis() + IDLE_SECONDS * 1000L;
			// No ticks during idle window — prove absence of settle SELECTs / publishes
			while (System.currentTimeMillis() < deadline) {
				TimeUnit.MILLISECONDS.sleep(200);
			}
			wallMs = (System.nanoTime() - start) / 1_000_000L;
			record(new ComparisonMetrics(
				scenario, "RABBIT", r, wallMs,
				stats.getQueryExecutionCount(),
				0L,
				0L,
				pub,
				tradeRepository.count(),
				countDuplicateTradeOrders(),
				null, null, null,
				Map.of(
					"pendingOrders", seed.totalOrders,
					"stocks", seed.stocks.size(),
					"note", "no price ticks during idle window")));
		}
	}

	/** Goal 2 / 4: same price repeated → Rabbit change-gate suppresses publish; Scheduler still scans. */
	private void scenario2_samePriceRepeated() throws Exception {
		String scenario = "S2_same_price_repeated";
		int ticks = 30;
		for (int r = 1; r <= REPEATS; r++) {
			wipeDb();
			MultiSeed seed = seedStocks(20, 5, false);
			seedAllRedisPrices(seed, IDLE_TICK);
			warmRabbitCache(seed);

			// Scheduler: 30 ticks @ 1Hz equivalent burst (same work as 30s @ 1Hz; wall noted)
			schedulerReplica.resetCounters();
			Statistics stats = stats();
			stats.clear();
			long start = System.nanoTime();
			for (int i = 0; i < ticks; i++) {
				schedulerReplica.tick();
			}
			long wallMs = (System.nanoTime() - start) / 1_000_000L;
			record(new ComparisonMetrics(
				scenario, "SCHEDULER", r, wallMs,
				stats.getQueryExecutionCount(),
				schedulerReplica.getFullScanSelectCount(),
				schedulerReplica.getOrdersExamined(),
				0L,
				schedulerReplica.getSettleSuccess(),
				countDuplicateTradeOrders(),
				null, null, null,
				Map.of(
					"ticks", ticks,
					"mode", "burst_no_sleep_same_work_as_1Hz",
					"pendingOrders", seed.totalOrders)));

			// Rabbit: first tick publishes (absent→set), remaining same-price → TTL only
			wipeTradesAndResettlePending(seed);
			clearAllStockPrices(seed);
			warmRabbitCache(seed);
			stats.clear();
			start = System.nanoTime();
			long pub = 0;
			Stock target = seed.stocks.get(0);
			for (int i = 0; i < ticks; i++) {
				if (koreaWebSocketClient.processPriceTick(target.getStockCode(), IDLE_TICK)) {
					pub++;
				}
			}
			// Allow any async listener work from the single first publish to finish
			TimeUnit.SECONDS.sleep(2);
			wallMs = (System.nanoTime() - start) / 1_000_000L;
			EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(target.getId());
			Map<String, Object> extras = new LinkedHashMap<>();
			extras.put("ticks", ticks);
			extras.put("firstPublishOnlyExpected", true);
			extras.put("listenerCached", sample == null ? -1 : sample.cachedCount);
			extras.put("listenerCandidates", sample == null ? -1 : sample.candidateCount);
			record(new ComparisonMetrics(
				scenario, "RABBIT", r, wallMs,
				stats.getQueryExecutionCount(),
				0L,
				sample == null ? 0L : sample.cachedCount,
				pub,
				tradeRepository.count(),
				countDuplicateTradeOrders(),
				null, null, null,
				extras));
			assertThat(pub).isEqualTo(1L);
		}
	}

	/** Goal 2: only specific stock(s) change — compare query scope. */
	private void scenario3_scopedStockChange(int stockCount) throws Exception {
		String scenario = "S3_scoped_" + stockCount + "_stocks";
		for (int r = 1; r <= REPEATS; r++) {
			wipeDb();
			MultiSeed seed = seedStocks(stockCount, 1, true); // 1 matching order per stock
			seedAllRedisPrices(seed, IDLE_TICK); // start unmet
			warmRabbitCache(seed);

			Stock changed = seed.stocks.get(0);

			// Scheduler: one tick after changing Redis price for ONE stock
			redisTemplate.opsForValue().set("stockPrice::" + changed.getStockCode(), MATCH_TICK);
			schedulerReplica.resetCounters();
			Statistics stats = stats();
			stats.clear();
			long start = System.nanoTime();
			schedulerReplica.tick();
			long wallMs = (System.nanoTime() - start) / 1_000_000L;
			record(new ComparisonMetrics(
				scenario, "SCHEDULER", r, wallMs,
				stats.getQueryExecutionCount(),
				schedulerReplica.getFullScanSelectCount(),
				schedulerReplica.getOrdersExamined(),
				0L,
				schedulerReplica.getSettleSuccess(),
				countDuplicateTradeOrders(),
				null, null, null,
				Map.of(
					"stocks", stockCount,
					"changedStocks", 1,
					"pendingOrders", seed.totalOrders,
					"redisPriceGets", schedulerReplica.getRedisPriceGets())));
			assertThat(schedulerReplica.getOrdersExamined()).isEqualTo(stockCount);
			assertThat(schedulerReplica.getSettleSuccess()).isEqualTo(1L);

			// Rabbit: only processPriceTick for the changed stock
			wipeTradesAndResettlePending(seed);
			seedAllRedisPrices(seed, IDLE_TICK);
			warmRabbitCache(seed);
			EventSettleTimingProbe.enable();
			stats.clear();
			start = System.nanoTime();
			assertThat(koreaWebSocketClient.processPriceTick(changed.getStockCode(), MATCH_TICK)).isTrue();
			awaitSettled(seed.matchingOrderIdsByStock.get(changed.getId()), 45_000L);
			wallMs = (System.nanoTime() - start) / 1_000_000L;
			EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(changed.getId());
			assertThat(sample).isNotNull();
			record(new ComparisonMetrics(
				scenario, "RABBIT", r, wallMs,
				stats.getQueryExecutionCount(),
				0L,
				sample.cachedCount,
				1L,
				tradeRepository.count(),
				countDuplicateTradeOrders(),
				null, null, null,
				Map.of(
					"stocks", stockCount,
					"changedStocks", 1,
					"pendingOrders", seed.totalOrders,
					"cachedOnChangedStock", sample.cachedCount,
					"candidates", sample.candidateCount,
					"settledOnEvent", sample.settledCount)));
			assertThat(sample.cachedCount).isEqualTo(1);
			assertThat(sample.settledCount).isEqualTo(1);
			EventSettleTimingProbe.disable();
			assertThat(tradeRepository.count()).isEqualTo(1L);
		}
	}

	/** Goal 3: price-change → SETTLE latency avg / P95 / max. */
	private void scenario4_priceChangeToSettleLatency() throws Exception {
		String scenario = "S4_change_to_settle_latency";
		int samplesPerRepeat = 8;

		for (int r = 1; r <= REPEATS; r++) {
			List<Long> schedLatencies = new ArrayList<>();
			List<Long> rabbitLatencies = new ArrayList<>();

			// Scheduler: background 1Hz loop; change arrives mid-interval (~500ms after tick)
			for (int s = 0; s < samplesPerRepeat; s++) {
				wipeDb();
				MultiSeed seed = seedStocks(5, 1, true);
				seedAllRedisPrices(seed, IDLE_TICK);
				Stock target = seed.stocks.get(0);
				Order match = seed.ordersByStock.get(target.getId()).get(0);

				schedulerReplica.resetCounters();
				Thread loop = new Thread(() -> {
					try {
						while (!Thread.currentThread().isInterrupted()) {
							schedulerReplica.tick();
							TimeUnit.MILLISECONDS.sleep(LegacySettleSchedulerReplica.INTERVAL_MS);
						}
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
				}, "legacy-sched-loop");
				loop.setDaemon(true);
				loop.start();
				TimeUnit.MILLISECONDS.sleep(500); // mid-interval arrival
				long t0 = System.nanoTime();
				redisTemplate.opsForValue().set("stockPrice::" + target.getStockCode(), MATCH_TICK);
				awaitOrderSettled(match.getId(), 10_000L);
				long latencyMs = (System.nanoTime() - t0) / 1_000_000L;
				schedLatencies.add(latencyMs);
				loop.interrupt();
				loop.join(3_000L);
			}

			List<Long> schedSorted = ComparisonMetrics.sortedCopy(schedLatencies);
			long schedAvg = Math.round(schedLatencies.stream().mapToLong(Long::longValue).average().orElse(0));
			record(new ComparisonMetrics(
				scenario, "SCHEDULER", r, schedLatencies.stream().mapToLong(Long::longValue).sum(),
				-1L, -1L, -1L, 0L,
				samplesPerRepeat,
				countDuplicateTradeOrders(),
				schedAvg,
				ComparisonMetrics.percentile(schedSorted, 0.95),
				schedSorted.get(schedSorted.size() - 1),
				Map.of(
					"samples", samplesPerRepeat,
					"arrivalOffsetMs", 500,
					"rawMs", schedLatencies.toString())));

			// Rabbit: processPriceTick → await SETTLE
			for (int s = 0; s < samplesPerRepeat; s++) {
				wipeDb();
				MultiSeed seed = seedStocks(5, 1, true);
				clearAllStockPrices(seed);
				warmRabbitCache(seed);
				Stock target = seed.stocks.get(0);
				Order match = seed.ordersByStock.get(target.getId()).get(0);
				seedRedisMapping(target);
				long t0 = System.nanoTime();
				assertThat(koreaWebSocketClient.processPriceTick(target.getStockCode(), MATCH_TICK)).isTrue();
				awaitOrderSettled(match.getId(), 45_000L);
				rabbitLatencies.add((System.nanoTime() - t0) / 1_000_000L);
			}
			List<Long> rabbitSorted = ComparisonMetrics.sortedCopy(rabbitLatencies);
			long rabbitAvg = Math.round(rabbitLatencies.stream().mapToLong(Long::longValue).average().orElse(0));
			record(new ComparisonMetrics(
				scenario, "RABBIT", r, rabbitLatencies.stream().mapToLong(Long::longValue).sum(),
				-1L, -1L, -1L, samplesPerRepeat,
				samplesPerRepeat,
				countDuplicateTradeOrders(),
				rabbitAvg,
				ComparisonMetrics.percentile(rabbitSorted, 0.95),
				rabbitSorted.get(rabbitSorted.size() - 1),
				Map.of(
					"samples", samplesPerRepeat,
					"rawMs", rabbitLatencies.toString())));
		}
	}

	private void record(ComparisonMetrics m) {
		allResults.add(m);
		System.out.println("COMPARE_ROW " + m.toJsonLine());
	}

	private void writeReports() throws Exception {
		Path jsonl = reportDir.resolve("comparison-" + runStamp + ".jsonl");
		Path md = reportDir.resolve("comparison-" + runStamp + ".md");
		StringBuilder jsonBody = new StringBuilder();
		for (ComparisonMetrics m : allResults) {
			jsonBody.append(m.toJsonLine()).append('\n');
		}
		Files.writeString(jsonl, jsonBody.toString(), StandardCharsets.UTF_8);

		StringBuilder mdBody = new StringBuilder();
		mdBody.append("# Scheduler vs Rabbit — raw harness output\n\n");
		mdBody.append("- stamp: ").append(runStamp).append(" Asia/Seoul\n");
		mdBody.append("- repeats: ").append(REPEATS).append('\n');
		mdBody.append("- idleSeconds: ").append(IDLE_SECONDS).append('\n');
		mdBody.append("- tree: mockstalk-rabbit-bench-enterprise (expect HEAD 81d3b8f7)\n\n");
		mdBody.append("| scenario | side | repeat | wallMs | sqlSelect | fullScanSelect | ordersExamined | publish | settleOk | dup | latAvg | latP95 | latMax |\n");
		mdBody.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
		for (ComparisonMetrics m : allResults) {
			mdBody.append('|').append(m.scenario)
				.append('|').append(m.side)
				.append('|').append(m.repeatIndex)
				.append('|').append(m.wallMs)
				.append('|').append(m.sqlSelectCount)
				.append('|').append(m.fullScanSelectCount)
				.append('|').append(m.ordersExamined)
				.append('|').append(m.publishCount)
				.append('|').append(m.settleSuccess)
				.append('|').append(m.duplicateSettles)
				.append('|').append(m.latencyAvgMs == null ? "-" : m.latencyAvgMs)
				.append('|').append(m.latencyP95Ms == null ? "-" : m.latencyP95Ms)
				.append('|').append(m.latencyMaxMs == null ? "-" : m.latencyMaxMs)
				.append("|\n");
		}
		Files.writeString(md, mdBody.toString(), StandardCharsets.UTF_8);
		System.out.println("COMPARE_REPORT jsonl=" + jsonl.toAbsolutePath());
		System.out.println("COMPARE_REPORT md=" + md.toAbsolutePath());
	}

	private Statistics stats() {
		return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
	}

	private void wipeDb() {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		accountRepository.deleteAll();
		stockRepository.deleteAll();
		userRepository.deleteAll();
		entityManager.clear();
	}

	/** After scheduler settle, restore COMPLETED pending for Rabbit side of the same seed shape. */
	private void wipeTradesAndResettlePending(MultiSeed previous) {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		entityManager.clear();
		// Recreate orders on existing stocks/accounts
		previous.ordersByStock.clear();
		previous.matchingOrderIdsByStock.clear();
		previous.totalOrders = 0;
		for (Stock stock : previous.stocks) {
			Account account = previous.accountByStock.get(stock.getId());
			List<Order> orders = new ArrayList<>();
			List<Long> matching = new ArrayList<>();
			int n = previous.ordersPerStock;
			for (int i = 0; i < n; i++) {
				boolean match = previous.matching;
				Order o = orderRepository.save(Order.builder()
					.account(account)
					.stock(stock)
					.quantity(1L)
					.price(match ? MATCH_LIMIT : new BigDecimal("9000"))
					.totalPrice(match ? MATCH_LIMIT : new BigDecimal("9000"))
					.type(Type.LIMIT_BUY)
					.orderStatus(OrderStatus.COMPLETED)
					.build());
				orders.add(o);
				if (match) {
					matching.add(o.getId());
				}
			}
			previous.ordersByStock.put(stock.getId(), orders);
			previous.matchingOrderIdsByStock.put(stock.getId(), matching);
			previous.totalOrders += orders.size();
			redisTemplate.delete("completeOrders:" + stock.getId());
		}
	}

	private void warmRabbitCache(MultiSeed seed) {
		for (List<Order> orders : seed.ordersByStock.values()) {
			for (Order o : orders) {
				completeOrderRedisCache.add(o);
			}
		}
	}

	private void seedAllRedisPrices(MultiSeed seed, String price) {
		for (Stock stock : seed.stocks) {
			seedRedisMapping(stock);
			redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), price);
		}
	}

	private void clearAllStockPrices(MultiSeed seed) {
		for (Stock stock : seed.stocks) {
			seedRedisMapping(stock);
			redisTemplate.delete("stockPrice::" + stock.getStockCode());
		}
	}

	private void seedRedisMapping(Stock stock) {
		redisTemplate.opsForValue().set("stockCode:" + stock.getStockCode(), stock.getId());
	}

	private MultiSeed seedStocks(int stockCount, int ordersPerStock, boolean matching) {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("cmp-" + suffix + "@example.com")
			.password("pw")
			.nickname("cmp-" + suffix)
			.walletAddress("wallet-cmp-" + suffix)
			.userRole(UserRole.USER)
			.build());
		BigDecimal bal = MATCH_LIMIT.multiply(BigDecimal.valueOf(stockCount * ordersPerStock + 100L));
		Account account = accountRepository.save(Account.builder()
			.accountName("cmp-acct")
			.password("pw")
			.initialBalance(bal)
			.currentBalance(bal)
			.isActive(true)
			.user(user)
			.build());

		MultiSeed seed = new MultiSeed(ordersPerStock, matching);
		for (int i = 0; i < stockCount; i++) {
			Stock stock = stockRepository.save(Stock.builder()
				.stockName("CMP " + suffix + "-" + i)
				.stockCode("C" + suffix + i)
				.stockStatus(StockStatus.ACTIVE)
				.build());
			seed.stocks.add(stock);
			seed.accountByStock.put(stock.getId(), account);
			List<Order> orders = new ArrayList<>();
			List<Long> matchingIds = new ArrayList<>();
			for (int j = 0; j < ordersPerStock; j++) {
				BigDecimal limit = matching ? MATCH_LIMIT : new BigDecimal("9000");
				Order o = orderRepository.save(Order.builder()
					.account(account)
					.stock(stock)
					.quantity(1L)
					.price(limit)
					.totalPrice(limit)
					.type(Type.LIMIT_BUY)
					.orderStatus(OrderStatus.COMPLETED)
					.build());
				orders.add(o);
				if (matching) {
					matchingIds.add(o.getId());
				}
			}
			seed.ordersByStock.put(stock.getId(), orders);
			seed.matchingOrderIdsByStock.put(stock.getId(), matchingIds);
			seed.totalOrders += orders.size();
		}
		return seed;
	}

	private void awaitSettled(List<Long> orderIds, long timeoutMs) throws InterruptedException {
		if (orderIds == null || orderIds.isEmpty()) {
			return;
		}
		for (Long id : orderIds) {
			awaitOrderSettled(id, timeoutMs);
		}
	}

	private void awaitOrderSettled(long orderId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			boolean ok = tradeRepository.countByOrderId(orderId) >= 1
				&& orderRepository.findById(orderId).map(o -> o.getOrderStatus() == OrderStatus.SETTLE).orElse(false);
			if (ok) {
				return;
			}
			TimeUnit.MILLISECONDS.sleep(20);
		}
		throw new AssertionError("timeout waiting SETTLE orderId=" + orderId
			+ " trades=" + tradeRepository.count());
	}

	private long countDuplicateTradeOrders() {
		return entityManager.createQuery(
				"select t.orderId from Trade t group by t.orderId having count(t) > 1", Long.class)
			.getResultList()
			.size();
	}

	private static final class MultiSeed {
		final List<Stock> stocks = new ArrayList<>();
		final Map<Long, Account> accountByStock = new LinkedHashMap<>();
		final Map<Long, List<Order>> ordersByStock = new LinkedHashMap<>();
		final Map<Long, List<Long>> matchingOrderIdsByStock = new LinkedHashMap<>();
		final int ordersPerStock;
		final boolean matching;
		int totalOrders;

		MultiSeed(int ordersPerStock, boolean matching) {
			this.ordersPerStock = ordersPerStock;
			this.matching = matching;
		}
	}
}
