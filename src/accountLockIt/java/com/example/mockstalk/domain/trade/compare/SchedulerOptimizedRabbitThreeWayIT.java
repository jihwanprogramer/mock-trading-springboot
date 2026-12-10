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
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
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

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.common.scheduled.scheduler;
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
 * Three-way compare: Legacy Scheduler (1 s full-scan) vs Optimized Scheduler (100 ms,
 * Redis change-detect + stock-scoped) vs Rabbit {@code stock.price}.
 * <p>
 * S1 / S3 / S4 definitions match {@link SchedulerVsRabbitComparisonIT} (idle / scoped /
 * price→SETTLE latency). 10k fair seed matches {@link LargeScaleSeed} (10 000 / 30 / 60 s / 3).
 * Test-only; does not modify prod P1/P2/lock/settle. Prior JSONL artifacts are never overwritten
 * (new report stamp + directory).
 */
@Tag("account-lock-it")
@Tag("scheduler-optimized-rabbit")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("account-lock-it")
@Testcontainers(disabledWithoutDocker = true)
class SchedulerOptimizedRabbitThreeWayIT {

	private static final BigDecimal MATCH_LIMIT = new BigDecimal("10000");
	private static final String MATCH_TICK = "9900";
	private static final String IDLE_TICK = "11000";
	private static final int REPEATS = Integer.getInteger("compare.repeats", 3);
	private static final long WINDOW_SECONDS = Long.getLong("compare.windowSeconds", 60L);
	private static final int STOCKS_10K = Integer.getInteger("compare.stocks", 30);
	private static final int ORDERS_10K = Integer.getInteger("compare.orderCount", 10_000);
	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	private static final DateTimeFormatter TS =
		DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(SEOUL);

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_3way_cmp")
		.withUsername("it")
		.withPassword("it");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7"))
		.withExposedPorts(6379);

	@Container
	static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:3-management"));

	@DynamicPropertySource
	static void props(DynamicPropertyRegistry registry) {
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
		registry.add("spring.rabbitmq.listener.simple.concurrency", () -> "1");
		registry.add("spring.rabbitmq.listener.simple.max-concurrency", () -> "1");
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
	private DataSource dataSource;
	@Autowired
	private EntityManagerFactory entityManagerFactory;
	@Autowired
	private ConnectionFactory rabbitConnectionFactory;
	@PersistenceContext
	private EntityManager entityManager;

	private final List<ComparisonMetrics> rows = new ArrayList<>();
	private LegacySettleSchedulerReplica legacy;
	private OptimizedSettleSchedulerReplica optimized;
	private LargeScaleSeed seeder;
	private RabbitAdmin rabbitAdmin;
	private JdbcTemplate jdbc;
	private Path reportDir;
	private String runStamp;

	@BeforeEach
	void setUp() throws Exception {
		wipeAll();
		legacy = new LegacySettleSchedulerReplica(orderRepository, redisTemplate, tradeService);
		optimized = new OptimizedSettleSchedulerReplica(orderRepository, redisTemplate, tradeService);
		seeder = new LargeScaleSeed(userRepository, accountRepository, stockRepository, dataSource, redisTemplate);
		rabbitAdmin = new RabbitAdmin(rabbitConnectionFactory);
		jdbc = new JdbcTemplate(dataSource);
		runStamp = TS.format(Instant.now()).replace(':', '-');
		reportDir = Path.of("build", "reports", "scheduler-vs-optimized-vs-rabbit");
		Files.createDirectories(reportDir);
	}

	@Test
	@Tag("three-way-smoke")
	@DisplayName("Smoke: small-data integrity for Legacy / Optimized / Rabbit (S1/S3/S4 shapes)")
	void smokeIntegrity() throws Exception {
		System.out.printf("THREEWAY_SMOKE_START stamp=%s Asia/Seoul head=81d3b8f7%n", runStamp);
		rows.clear();

		// --- S1 shape idle 5s (short) ---
		wipeAll();
		SmokeSeed smoke = seedSmoke(10, 5, false);
		seedPrices(smoke, IDLE_TICK);
		warmRabbit(smoke);

		legacy.resetCounters();
		Statistics stats = stats();
		stats.clear();
		long deadline = System.currentTimeMillis() + 5_000L;
		while (System.currentTimeMillis() < deadline) {
			legacy.tick();
			TimeUnit.MILLISECONDS.sleep(LegacySettleSchedulerReplica.INTERVAL_MS);
		}
		assertThat(legacy.getFullScanSelectCount()).isGreaterThan(0);
		assertThat(legacy.getSettleSuccess()).isZero();
		assertThat(countDups()).isZero();

		optimized.watchAll(smoke.stocks);
		optimized.baselineFromRedis();
		optimized.resetCounters();
		stats.clear();
		deadline = System.currentTimeMillis() + 5_000L;
		optimized.runUntil(deadline, OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_RATE);
		assertThat(optimized.getDetectionRedisGets()).isGreaterThan(0);
		assertThat(optimized.getStockScopedSelectCount()).isZero();
		assertThat(optimized.getOrdersExamined()).isZero();
		assertThat(optimized.getSettleSuccess()).isZero();
		assertThat(countDups()).isZero();

		drainQueue();
		stats.clear();
		deadline = System.currentTimeMillis() + 5_000L;
		while (System.currentTimeMillis() < deadline) {
			TimeUnit.MILLISECONDS.sleep(200);
		}
		assertThat(tradeRepository.count()).isZero();

		// --- S3 shape: one of N changes ---
		wipeAll();
		smoke = seedSmoke(20, 1, true);
		seedPrices(smoke, IDLE_TICK);
		warmRabbit(smoke);
		Stock changed = smoke.stocks.get(0);

		redisTemplate.opsForValue().set("stockPrice::" + changed.getStockCode(), MATCH_TICK);
		legacy.resetCounters();
		legacy.tick();
		assertThat(legacy.getOrdersExamined()).isEqualTo(20);
		assertThat(legacy.getSettleSuccess()).isEqualTo(1L);
		assertThat(countDups()).isZero();

		wipeTradesRestoreSmoke(smoke);
		seedPrices(smoke, IDLE_TICK);
		optimized.watchAll(smoke.stocks);
		optimized.baselineFromRedis();
		optimized.resetCounters();
		redisTemplate.opsForValue().set("stockPrice::" + changed.getStockCode(), MATCH_TICK);
		optimized.tick();
		assertThat(optimized.getStockScopedSelectCount()).isEqualTo(1L);
		assertThat(optimized.getOrdersExamined()).isEqualTo(1L);
		assertThat(optimized.getSettleSuccess()).isEqualTo(1L);
		assertThat(countDups()).isZero();

		wipeTradesRestoreSmoke(smoke);
		seedPrices(smoke, IDLE_TICK);
		warmRabbit(smoke);
		EventSettleTimingProbe.enable();
		assertThat(koreaWebSocketClient.processPriceTick(changed.getStockCode(), MATCH_TICK)).isTrue();
		awaitSettled(smoke.matching.get(changed.getId()), 45_000L);
		EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(changed.getId());
		assertThat(sample).isNotNull();
		assertThat(sample.cachedCount).isEqualTo(1);
		assertThat(sample.settledCount).isEqualTo(1);
		EventSettleTimingProbe.disable();
		assertThat(countDups()).isZero();

		// --- S4 shape: latency sample each arm ---
		wipeAll();
		smoke = seedSmoke(5, 1, true);
		seedPrices(smoke, IDLE_TICK);
		Stock target = smoke.stocks.get(0);
		Order match = smoke.ordersByStock.get(target.getId()).get(0);
		legacy.resetCounters();
		Thread loop = new Thread(() -> {
			try {
				while (!Thread.currentThread().isInterrupted()) {
					legacy.tick();
					TimeUnit.MILLISECONDS.sleep(LegacySettleSchedulerReplica.INTERVAL_MS);
				}
			} catch (InterruptedException ie) {
				Thread.currentThread().interrupt();
			}
		}, "smoke-legacy");
		loop.setDaemon(true);
		loop.start();
		TimeUnit.MILLISECONDS.sleep(500);
		long t0 = System.nanoTime();
		redisTemplate.opsForValue().set("stockPrice::" + target.getStockCode(), MATCH_TICK);
		awaitOrderSettled(match.getId(), 10_000L);
		long legacyLat = (System.nanoTime() - t0) / 1_000_000L;
		loop.interrupt();
		loop.join(3_000L);
		assertThat(legacyLat).isGreaterThan(0);
		assertThat(countDups()).isZero();

		wipeTradesRestoreSmoke(smoke);
		seedPrices(smoke, IDLE_TICK);
		match = smoke.ordersByStock.get(target.getId()).get(0);
		optimized.watchAll(smoke.stocks);
		optimized.baselineFromRedis();
		optimized.resetCounters();
		AtomicStop stop = new AtomicStop();
		Thread optLoop = new Thread(() -> {
			try {
				while (!stop.stop) {
					long start = System.nanoTime();
					long wall = optimized.tick();
					optimized.awaitCadence(OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_RATE, start, wall);
				}
			} catch (InterruptedException ie) {
				Thread.currentThread().interrupt();
			}
		}, "smoke-opt");
		optLoop.setDaemon(true);
		optLoop.start();
		TimeUnit.MILLISECONDS.sleep(50); // mid-interval for 100ms
		t0 = System.nanoTime();
		redisTemplate.opsForValue().set("stockPrice::" + target.getStockCode(), MATCH_TICK);
		awaitOrderSettled(match.getId(), 10_000L);
		long optLat = (System.nanoTime() - t0) / 1_000_000L;
		stop.stop = true;
		optLoop.join(3_000L);
		assertThat(optLat).isGreaterThan(0);
		assertThat(countDups()).isZero();

		wipeTradesRestoreSmoke(smoke);
		clearPrices(smoke);
		warmRabbit(smoke);
		for (Stock st : smoke.stocks) {
			redisTemplate.opsForValue().set("stockCode:" + st.getStockCode(), st.getId());
		}
		match = smoke.ordersByStock.get(target.getId()).get(0);
		t0 = System.nanoTime();
		assertThat(koreaWebSocketClient.processPriceTick(target.getStockCode(), MATCH_TICK)).isTrue();
		awaitOrderSettled(match.getId(), 45_000L);
		long rabbitLat = (System.nanoTime() - t0) / 1_000_000L;
		assertThat(rabbitLat).isGreaterThan(0);
		assertThat(countDups()).isZero();

		// Cadence probe: fixedRate vs fixedDelay (idle, detection-only)
		wipeAll();
		smoke = seedSmoke(5, 1, false);
		seedPrices(smoke, IDLE_TICK);
		optimized.watchAll(smoke.stocks);
		optimized.baselineFromRedis();
		optimized.resetCounters();
		optimized.runUntil(System.currentTimeMillis() + 2_000L, OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_RATE);
		Map<String, Object> rateExtras = optimized.cadenceExtras();
		optimized.resetCounters();
		optimized.baselineFromRedis();
		optimized.runUntil(System.currentTimeMillis() + 2_000L, OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_DELAY);
		Map<String, Object> delayExtras = optimized.cadenceExtras();

		Path smokeOut = reportDir.resolve("smoke-" + runStamp + ".md");
		Files.writeString(smokeOut, """
			# Three-way smoke (Asia/Seoul %s)
			- legacyLatMs=%d optLatMs=%d rabbitLatMs=%d
			- fixedRate cadence=%s
			- fixedDelay cadence=%s
			- dups=0 settle integrity OK
			""".formatted(runStamp, legacyLat, optLat, rabbitLat, rateExtras, delayExtras),
			StandardCharsets.UTF_8);
		System.out.printf(
			"THREEWAY_SMOKE_DONE legacyLat=%d optLat=%d rabbitLat=%d rateInterval=%s delayInterval=%s out=%s%n",
			legacyLat, optLat, rabbitLat, rateExtras.get("actualIntervalMeanMs"),
			delayExtras.get("actualIntervalMeanMs"), smokeOut.toAbsolutePath());
	}

	@Test
	@Tag("three-way-10k")
	@DisplayName("10k three-way S1/S3/S4: Legacy vs Optimized vs Rabbit")
	void threeWay10k() throws Exception {
		System.out.printf(
			"THREEWAY_10K_START orders=%d stocks=%d repeats=%d windowSec=%d stamp=%s Asia/Seoul head=81d3b8f7%n",
			ORDERS_10K, STOCKS_10K, REPEATS, WINDOW_SECONDS, runStamp);
		rows.clear();
		assertThat(ORDERS_10K).isGreaterThanOrEqualTo(STOCKS_10K);

		LargeScaleSeed.SeedResult seed = seeder.seed(STOCKS_10K, ORDERS_10K);
		System.out.printf("THREEWAY_SEED seedMs=%d inserted=%d (EXCLUDED)%n", seed.seedMs(), seed.inserted());
		assertThat(seed.inserted()).isEqualTo(ORDERS_10K);
		warmup(seed);

		cadenceCalibration(seed);
		s1_idle(seed);
		s3_scoped(seed);
		s4_latency(seed);

		writeReports(seed);
		assertThat(rows).isNotEmpty();
		assertThat(rows.stream().mapToLong(r -> r.duplicateSettles).sum()).isZero();
		System.out.printf("THREEWAY_10K_DONE results=%d dir=%s%n", rows.size(), reportDir.toAbsolutePath());
	}

	/** Short fixedRate vs fixedDelay idle probe (detection cost only). */
	private void cadenceCalibration(LargeScaleSeed.SeedResult seed) throws Exception {
		String scenario = "S0_cadence_probe_orders" + ORDERS_10K;
		resetPrices(seed);
		optimized.watchAll(seed.stocks());
		optimized.baselineFromRedis();

		optimized.resetCounters();
		Statistics stats = stats();
		stats.clear();
		long wallRate = optimized.runUntil(System.currentTimeMillis() + 3_000L,
			OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_RATE);
		record(scenario, "OPTIMIZED_FIXED_RATE", 1, wallRate, stats.getQueryExecutionCount(),
			0L, optimized.getOrdersExamined(), 0L, optimized.getSettleSuccess(), countDups(),
			null, null, null, merge(optimized.cadenceExtras(), Map.of(
				"note", "idle detection-only; DB skip expected",
				"seedExcludedMs", seed.seedMs())));

		optimized.resetCounters();
		stats.clear();
		long wallDelay = optimized.runUntil(System.currentTimeMillis() + 3_000L,
			OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_DELAY);
		record(scenario, "OPTIMIZED_FIXED_DELAY", 1, wallDelay, stats.getQueryExecutionCount(),
			0L, optimized.getOrdersExamined(), 0L, optimized.getSettleSuccess(), countDups(),
			null, null, null, merge(optimized.cadenceExtras(), Map.of(
				"note", "idle detection-only; DB skip expected",
				"seedExcludedMs", seed.seedMs())));
	}

	/** S1 — no price change for windowSeconds (ComparisonIT definition; 10k seed). */
	private void s1_idle(LargeScaleSeed.SeedResult seed) throws Exception {
		String scenario = "S1_idle_" + WINDOW_SECONDS + "s_orders" + ORDERS_10K;
		for (int r = 1; r <= REPEATS; r++) {
			resetPrices(seed);
			drainQueue();

			// A. Legacy
			legacy.resetCounters();
			Statistics stats = stats();
			stats.clear();
			long start = System.nanoTime();
			long deadline = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
			while (System.currentTimeMillis() < deadline) {
				legacy.tick();
				long sleep = Math.min(LegacySettleSchedulerReplica.INTERVAL_MS,
					Math.max(0L, deadline - System.currentTimeMillis()));
				if (sleep > 0) {
					TimeUnit.MILLISECONDS.sleep(sleep);
				}
			}
			long wall = (System.nanoTime() - start) / 1_000_000L;
			record(scenario, "SCHEDULER", r, wall, stats.getQueryExecutionCount(),
				legacy.getFullScanSelectCount(), legacy.getOrdersExamined(), 0L, 0L, countDups(),
				null, null, null, Map.of(
					"ticks", legacy.getTickCount(),
					"redisPriceGets", legacy.getRedisPriceGets(),
					"scanQueryMs", legacy.getScanQueryMs(),
					"maxTickMs", legacy.getMaxTickMs(),
					"missedTicks", Math.max(0L, WINDOW_SECONDS - legacy.getTickCount()),
					"pendingOrders", ORDERS_10K,
					"stocks", STOCKS_10K,
					"seedExcludedMs", seed.seedMs()));

			// B. Optimized
			resetPrices(seed);
			optimized.watchAll(seed.stocks());
			optimized.baselineFromRedis();
			optimized.resetCounters();
			stats.clear();
			start = System.nanoTime();
			deadline = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
			optimized.runUntil(deadline, OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_RATE);
			wall = (System.nanoTime() - start) / 1_000_000L;
			Map<String, Object> optEx = new LinkedHashMap<>(optimized.cadenceExtras());
			optEx.put("pendingOrders", ORDERS_10K);
			optEx.put("stocks", STOCKS_10K);
			optEx.put("fullScanSelectCount", 0);
			optEx.put("seedExcludedMs", seed.seedMs());
			optEx.put("note", "Redis detection every tick; DB skipped when no change");
			record(scenario, "OPTIMIZED", r, wall, stats.getQueryExecutionCount(),
				0L, optimized.getOrdersExamined(), 0L, optimized.getSettleSuccess(), countDups(),
				null, null, null, optEx);
			assertThat(optimized.getStockScopedSelectCount()).isZero();
			assertThat(optimized.getOrdersExamined()).isZero();

			// C. Rabbit idle (no ticks)
			drainQueue();
			stats.clear();
			start = System.nanoTime();
			deadline = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
			long maxQ = 0;
			while (System.currentTimeMillis() < deadline) {
				maxQ = Math.max(maxQ, queueDepth());
				TimeUnit.MILLISECONDS.sleep(200);
			}
			wall = (System.nanoTime() - start) / 1_000_000L;
			record(scenario, "RABBIT", r, wall, stats.getQueryExecutionCount(),
				0L, 0L, 0L, tradeRepository.count(), countDups(),
				null, null, null, Map.of(
					"maxQueueDepth", maxQ,
					"pendingOrders", ORDERS_10K,
					"stocks", STOCKS_10K,
					"note", "no price ticks during idle window",
					"seedExcludedMs", seed.seedMs()));
		}
	}

	/** S3 — only 1 of N stocks changes (ComparisonIT definition; 10k/30 seed). */
	private void s3_scoped(LargeScaleSeed.SeedResult seed) throws Exception {
		String scenario = "S3_scoped_" + STOCKS_10K + "_stocks_orders" + ORDERS_10K;
		int expectedPerStock = ORDERS_10K / STOCKS_10K;
		for (int r = 1; r <= REPEATS; r++) {
			Stock changed = seed.stocks().get(0);
			Long matchOrderId = seed.matchableByStock().get(changed.getId()).get(0);

			// A. Legacy: one tick after Redis price change
			restoreMatchable(changed, matchOrderId);
			resetPrices(seed);
			redisTemplate.opsForValue().set("stockPrice::" + changed.getStockCode(), LargeScaleSeed.MATCH_PRICE);
			legacy.resetCounters();
			Statistics stats = stats();
			stats.clear();
			long start = System.nanoTime();
			legacy.tick();
			long wall = (System.nanoTime() - start) / 1_000_000L;
			record(scenario, "SCHEDULER", r, wall, stats.getQueryExecutionCount(),
				legacy.getFullScanSelectCount(), legacy.getOrdersExamined(), 0L,
				legacy.getSettleSuccess(), countDups(),
				null, null, null, Map.of(
					"stocks", STOCKS_10K,
					"changedStocks", 1,
					"pendingOrders", ORDERS_10K,
					"redisPriceGets", legacy.getRedisPriceGets(),
					"expectedExamined", ORDERS_10K));
			assertThat(legacy.getOrdersExamined()).isEqualTo(ORDERS_10K);
			assertThat(legacy.getSettleSuccess()).isEqualTo(1L);

			// B. Optimized
			restoreMatchable(changed, matchOrderId);
			resetPrices(seed);
			optimized.watchAll(seed.stocks());
			optimized.baselineFromRedis();
			optimized.resetCounters();
			stats.clear();
			redisTemplate.opsForValue().set("stockPrice::" + changed.getStockCode(), LargeScaleSeed.MATCH_PRICE);
			start = System.nanoTime();
			optimized.tick();
			wall = (System.nanoTime() - start) / 1_000_000L;
			Map<String, Object> optEx = new LinkedHashMap<>(optimized.cadenceExtras());
			optEx.put("stocks", STOCKS_10K);
			optEx.put("changedStocks", 1);
			optEx.put("pendingOrders", ORDERS_10K);
			optEx.put("expectedExaminedPerStock", expectedPerStock);
			optEx.put("pendingOnChangedStock", seed.pendingByStock().get(changed.getId()));
			record(scenario, "OPTIMIZED", r, wall, stats.getQueryExecutionCount(),
				0L, optimized.getOrdersExamined(), 0L, optimized.getSettleSuccess(), countDups(),
				null, null, null, optEx);
			assertThat(optimized.getStockScopedSelectCount()).isEqualTo(1L);
			assertThat(optimized.getOrdersExamined())
				.isEqualTo((long)seed.pendingByStock().get(changed.getId()));
			assertThat(optimized.getSettleSuccess()).isEqualTo(1L);

			// C. Rabbit
			restoreMatchable(changed, matchOrderId);
			resetPrices(seed);
			for (Stock st : seed.stocks()) {
				seeder.seedRedisMapping(st);
			}
			EventSettleTimingProbe.enable();
			stats.clear();
			start = System.nanoTime();
			assertThat(koreaWebSocketClient.processPriceTick(changed.getStockCode(), LargeScaleSeed.MATCH_PRICE))
				.isTrue();
			assertThat(awaitOrderSettled(matchOrderId, 45_000L)).isTrue();
			wall = (System.nanoTime() - start) / 1_000_000L;
			EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(changed.getId());
			assertThat(sample).isNotNull();
			record(scenario, "RABBIT", r, wall, stats.getQueryExecutionCount(),
				0L, sample.cachedCount, 1L, tradeRepository.countByOrderId(matchOrderId) > 0 ? 1L : 0L,
				countDups(),
				null, null, null, Map.of(
					"stocks", STOCKS_10K,
					"changedStocks", 1,
					"pendingOrders", ORDERS_10K,
					"cachedOnChangedStock", sample.cachedCount,
					"candidates", sample.candidateCount,
					"settledOnEvent", sample.settledCount,
					"queueLeft", queueDepth()));
			EventSettleTimingProbe.disable();
			assertThat(sample.settledCount).isEqualTo(1);
		}
	}

	/** S4 — price change → SETTLE latency (ComparisonIT definition; 10k backlog). */
	private void s4_latency(LargeScaleSeed.SeedResult seed) throws Exception {
		String scenario = "S4_change_to_settle_latency_orders" + ORDERS_10K;
		int samplesPerRepeat = 8;
		for (int r = 1; r <= REPEATS; r++) {
			List<Long> legacyLats = new ArrayList<>();
			List<Long> optLats = new ArrayList<>();
			List<Long> rabbitLats = new ArrayList<>();
			Random rnd = new Random(42L + r);

			for (int s = 0; s < samplesPerRepeat; s++) {
				Stock target = seed.stocks().get(s % seed.stocks().size());
				Long orderId = seed.matchableByStock().get(target.getId()).get(0);
				restoreMatchable(target, orderId);
				resetPrices(seed);
				legacy.resetCounters();
				AtomicStop stop = new AtomicStop();
				Thread loop = new Thread(() -> {
					try {
						while (!stop.stop) {
							legacy.tick();
							TimeUnit.MILLISECONDS.sleep(LegacySettleSchedulerReplica.INTERVAL_MS);
						}
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
				}, "s4-legacy");
				loop.setDaemon(true);
				loop.start();
				long offset = 50 + rnd.nextInt(900);
				TimeUnit.MILLISECONDS.sleep(offset);
				long t0 = System.nanoTime();
				redisTemplate.opsForValue().set("stockPrice::" + target.getStockCode(), LargeScaleSeed.MATCH_PRICE);
				boolean ok = awaitOrderSettled(orderId, 20_000L);
				long lat = (System.nanoTime() - t0) / 1_000_000L;
				stop.stop = true;
				loop.join(5_000L);
				if (ok) {
					legacyLats.add(lat);
				}
			}
			recordLatency(scenario, "SCHEDULER", r, legacyLats, samplesPerRepeat,
				Map.of("randomOffset", true, "arrivalOffsetRangeMs", "50-949",
					"unsettledAtEnd", countUnsettled(), "intervalMs", 1000));

			for (int s = 0; s < samplesPerRepeat; s++) {
				Stock target = seed.stocks().get(s % seed.stocks().size());
				Long orderId = seed.matchableByStock().get(target.getId()).get(0);
				restoreMatchable(target, orderId);
				resetPrices(seed);
				optimized.watchAll(seed.stocks());
				optimized.baselineFromRedis();
				optimized.resetCounters();
				AtomicStop stop = new AtomicStop();
				Thread loop = new Thread(() -> {
					try {
						while (!stop.stop) {
							long start = System.nanoTime();
							long wall = optimized.tick();
							optimized.awaitCadence(
								OptimizedSettleSchedulerReplica.ScheduleMode.FIXED_RATE, start, wall);
						}
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
				}, "s4-opt");
				loop.setDaemon(true);
				loop.start();
				long offset = 20 + rnd.nextInt(80); // mid-ish for 100ms
				TimeUnit.MILLISECONDS.sleep(offset);
				long t0 = System.nanoTime();
				redisTemplate.opsForValue().set("stockPrice::" + target.getStockCode(), LargeScaleSeed.MATCH_PRICE);
				boolean ok = awaitOrderSettled(orderId, 10_000L);
				long lat = (System.nanoTime() - t0) / 1_000_000L;
				stop.stop = true;
				loop.join(3_000L);
				if (ok) {
					optLats.add(lat);
				}
			}
			Map<String, Object> optLatEx = new LinkedHashMap<>();
			optLatEx.put("randomOffset", true);
			optLatEx.put("arrivalOffsetRangeMs", "20-99");
			optLatEx.put("intervalMs", OptimizedSettleSchedulerReplica.INTERVAL_MS);
			optLatEx.put("scheduleMode", "FIXED_RATE");
			optLatEx.put("unsettledAtEnd", countUnsettled());
			optLatEx.putAll(optimized.cadenceExtras());
			recordLatency(scenario, "OPTIMIZED", r, optLats, samplesPerRepeat, optLatEx);

			for (int s = 0; s < samplesPerRepeat; s++) {
				Stock target = seed.stocks().get(s % seed.stocks().size());
				Long orderId = seed.matchableByStock().get(target.getId()).get(0);
				restoreMatchable(target, orderId);
				seeder.clearAllPrices(seed.stocks());
				for (Stock st : seed.stocks()) {
					seeder.seedRedisMapping(st);
				}
				long t0 = System.nanoTime();
				boolean published = koreaWebSocketClient.processPriceTick(
					target.getStockCode(), LargeScaleSeed.MATCH_PRICE);
				boolean ok = published && awaitOrderSettled(orderId, 45_000L);
				long lat = (System.nanoTime() - t0) / 1_000_000L;
				if (ok) {
					rabbitLats.add(lat);
				}
			}
			recordLatency(scenario, "RABBIT", r, rabbitLats, samplesPerRepeat,
				Map.of("randomOffset", false, "unsettledAtEnd", countUnsettled(),
					"queueLeft", queueDepth()));
		}
	}

	private void recordLatency(String scenario, String side, int repeat, List<Long> samples,
		int attempted, Map<String, Object> extras) {
		Map<String, Object> ex = new LinkedHashMap<>(extras);
		ex.put("sampleN", samples.size());
		ex.put("attempted", attempted);
		ex.put("success", samples.size());
		ex.put("failOrMiss", attempted - samples.size());
		ex.put("rawMs", samples.toString());
		Long avg = null;
		Long p50 = null;
		Long p95 = null;
		Long max = null;
		if (!samples.isEmpty()) {
			List<Long> sorted = ComparisonMetrics.sortedCopy(samples);
			avg = Math.round(samples.stream().mapToLong(Long::longValue).average().orElse(0));
			p50 = ComparisonMetrics.percentile(sorted, 0.50);
			p95 = ComparisonMetrics.percentile(sorted, 0.95);
			max = sorted.get(sorted.size() - 1);
			ex.put("latencyP50Ms", p50);
		}
		record(scenario, side, repeat,
			samples.stream().mapToLong(Long::longValue).sum(),
			-1L, side.equals("SCHEDULER") ? -1L : 0L, -1L,
			side.equals("RABBIT") ? samples.size() : 0L,
			samples.size(), countDups(), avg, p95, max, ex);
	}

	private void record(String scenario, String side, int repeat, long wallMs, long sql,
		long fullScan, long examined, long publish, long settleOk, long dup,
		Long latAvg, Long latP95, Long latMax, Map<String, Object> extras) {
		ComparisonMetrics m = new ComparisonMetrics(
			scenario, side, repeat, wallMs, sql, fullScan, examined, publish, settleOk, dup,
			latAvg, latP95, latMax, extras);
		rows.add(m);
		System.out.println("THREEWAY_ROW " + m.toJsonLine());
	}

	private void writeReports(LargeScaleSeed.SeedResult seed) throws Exception {
		Path jsonl = reportDir.resolve("threeway-" + ORDERS_10K + "-" + runStamp + ".jsonl");
		Path md = reportDir.resolve("threeway-" + ORDERS_10K + "-" + runStamp + ".md");
		Path csv = reportDir.resolve("threeway-" + ORDERS_10K + "-" + runStamp + "-grafana.csv");
		StringBuilder json = new StringBuilder();
		for (ComparisonMetrics m : rows) {
			json.append(m.toJsonLine()).append('\n');
		}
		Files.writeString(jsonl, json.toString(), StandardCharsets.UTF_8);

		StringBuilder csvBody = new StringBuilder();
		csvBody.append("scenario,side,repeat,wallMs,sqlSelectCount,fullScanSelectCount,ordersExamined,publishCount,settleSuccess,duplicateSettles,latencyAvgMs,latencyP95Ms,latencyMaxMs\n");
		for (ComparisonMetrics m : rows) {
			csvBody.append(m.scenario).append(',')
				.append(m.side).append(',')
				.append(m.repeatIndex).append(',')
				.append(m.wallMs).append(',')
				.append(m.sqlSelectCount).append(',')
				.append(m.fullScanSelectCount).append(',')
				.append(m.ordersExamined).append(',')
				.append(m.publishCount).append(',')
				.append(m.settleSuccess).append(',')
				.append(m.duplicateSettles).append(',')
				.append(m.latencyAvgMs == null ? "" : m.latencyAvgMs).append(',')
				.append(m.latencyP95Ms == null ? "" : m.latencyP95Ms).append(',')
				.append(m.latencyMaxMs == null ? "" : m.latencyMaxMs).append('\n');
		}
		Files.writeString(csv, csvBody.toString(), StandardCharsets.UTF_8);

		StringBuilder mdBody = new StringBuilder();
		mdBody.append("# Three-way harness raw (Legacy / Optimized / Rabbit)\n\n");
		mdBody.append("- stamp: ").append(runStamp).append(" Asia/Seoul\n");
		mdBody.append("- orderCount: ").append(ORDERS_10K).append(" stocks: ").append(STOCKS_10K).append('\n');
		mdBody.append("- seedMs (excluded): ").append(seed.seedMs()).append('\n');
		mdBody.append("- repeats: ").append(REPEATS).append(" windowSec: ").append(WINDOW_SECONDS).append("\n\n");
		mdBody.append("| scenario | side | repeat | wallMs | sql | fullScan | examined | publish | settle | dup | latAvg | latP95 | latMax |\n");
		mdBody.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
		for (ComparisonMetrics m : rows) {
			mdBody.append('|').append(m.scenario).append('|').append(m.side).append('|')
				.append(m.repeatIndex).append('|').append(m.wallMs).append('|')
				.append(m.sqlSelectCount).append('|').append(m.fullScanSelectCount).append('|')
				.append(m.ordersExamined).append('|').append(m.publishCount).append('|')
				.append(m.settleSuccess).append('|').append(m.duplicateSettles).append('|')
				.append(m.latencyAvgMs == null ? "-" : m.latencyAvgMs).append('|')
				.append(m.latencyP95Ms == null ? "-" : m.latencyP95Ms).append('|')
				.append(m.latencyMaxMs == null ? "-" : m.latencyMaxMs).append("|\n");
		}
		Files.writeString(md, mdBody.toString(), StandardCharsets.UTF_8);
		System.out.println("THREEWAY_REPORT jsonl=" + jsonl.toAbsolutePath());
		System.out.println("THREEWAY_REPORT md=" + md.toAbsolutePath());
	}

	private void warmup(LargeScaleSeed.SeedResult seed) throws Exception {
		legacy.resetCounters();
		legacy.tick();
		optimized.watchAll(seed.stocks());
		optimized.baselineFromRedis();
		optimized.resetCounters();
		optimized.tick();
		Stock s0 = seed.stocks().get(0);
		redisTemplate.delete("stockPrice::" + s0.getStockCode());
		koreaWebSocketClient.processPriceTick(s0.getStockCode(), LargeScaleSeed.IDLE_PRICE);
		TimeUnit.SECONDS.sleep(1);
		drainQueue();
		resetPrices(seed);
		legacy.resetCounters();
		optimized.resetCounters();
		stats().clear();
	}

	private void resetPrices(LargeScaleSeed.SeedResult seed) {
		seeder.setAllPrices(seed.stocks(), LargeScaleSeed.IDLE_PRICE);
	}

	private void restoreMatchable(Stock stock, long orderId) {
		jdbc.update("DELETE FROM trade WHERE order_id = ?", orderId);
		jdbc.update("UPDATE orders SET order_status = ? WHERE id = ?",
			OrderStatus.COMPLETED.name(), orderId);
		entityManager.clear();
		Long accountId = jdbc.queryForObject("SELECT account_id FROM orders WHERE id = ?", Long.class, orderId);
		OrderCacheDto dto = OrderCacheDto.builder()
			.orderId(orderId)
			.accountId(accountId)
			.stockId(stock.getId())
			.quantity(1L)
			.price(LargeScaleSeed.BUY_MATCH)
			.totalPrice(LargeScaleSeed.BUY_MATCH)
			.type(Type.LIMIT_BUY)
			.status(OrderStatus.COMPLETED)
			.build();
		redisTemplate.opsForList().rightPush("completeOrders:" + stock.getId(), dto);
		redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), LargeScaleSeed.IDLE_PRICE);
	}

	private SmokeSeed seedSmoke(int stockCount, int ordersPerStock, boolean matching) {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("3w-" + suffix + "@example.com")
			.password("pw")
			.nickname("3w-" + suffix)
			.walletAddress("wallet-3w-" + suffix)
			.userRole(UserRole.USER)
			.build());
		BigDecimal bal = MATCH_LIMIT.multiply(BigDecimal.valueOf(stockCount * ordersPerStock + 100L));
		Account account = accountRepository.save(Account.builder()
			.accountName("3w-acct")
			.password("pw")
			.initialBalance(bal)
			.currentBalance(bal)
			.isActive(true)
			.user(user)
			.build());
		SmokeSeed seed = new SmokeSeed();
		seed.account = account;
		for (int i = 0; i < stockCount; i++) {
			Stock stock = stockRepository.save(Stock.builder()
				.stockName("3W " + suffix + "-" + i)
				.stockCode("W" + suffix + i)
				.stockStatus(StockStatus.ACTIVE)
				.build());
			seed.stocks.add(stock);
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
			seed.matching.put(stock.getId(), matchingIds);
		}
		return seed;
	}

	private void wipeTradesRestoreSmoke(SmokeSeed previous) {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		entityManager.clear();
		previous.ordersByStock.clear();
		previous.matching.clear();
		for (Stock stock : previous.stocks) {
			List<Order> orders = new ArrayList<>();
			List<Long> matching = new ArrayList<>();
			// Recreate one matching LIMIT_BUY @ MATCH_LIMIT for S3/S4 smoke shapes
			Order o = orderRepository.save(Order.builder()
				.account(previous.account)
				.stock(stock)
				.quantity(1L)
				.price(MATCH_LIMIT)
				.totalPrice(MATCH_LIMIT)
				.type(Type.LIMIT_BUY)
				.orderStatus(OrderStatus.COMPLETED)
				.build());
			orders.add(o);
			matching.add(o.getId());
			previous.ordersByStock.put(stock.getId(), orders);
			previous.matching.put(stock.getId(), matching);
			redisTemplate.delete("completeOrders:" + stock.getId());
		}
	}

	private void seedPrices(SmokeSeed seed, String price) {
		for (Stock stock : seed.stocks) {
			redisTemplate.opsForValue().set("stockCode:" + stock.getStockCode(), stock.getId());
			redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), price);
		}
	}

	private void clearPrices(SmokeSeed seed) {
		for (Stock stock : seed.stocks) {
			redisTemplate.delete("stockPrice::" + stock.getStockCode());
		}
	}

	private void warmRabbit(SmokeSeed seed) {
		for (List<Order> orders : seed.ordersByStock.values()) {
			for (Order o : orders) {
				completeOrderRedisCache.add(o);
			}
		}
	}

	private void wipeAll() {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		accountRepository.deleteAll();
		stockRepository.deleteAll();
		userRepository.deleteAll();
		entityManager.clear();
		var keys = redisTemplate.keys("*");
		if (keys != null && !keys.isEmpty()) {
			redisTemplate.delete(keys);
		}
	}

	private Statistics stats() {
		return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
	}

	private long queueDepth() {
		var info = rabbitAdmin.getQueueInfo(RabbitConfig.QUEUE_NAME);
		return info == null ? -1L : info.getMessageCount();
	}

	private void drainQueue() throws InterruptedException {
		long deadline = System.currentTimeMillis() + 10_000L;
		while (System.currentTimeMillis() < deadline && queueDepth() > 0) {
			TimeUnit.MILLISECONDS.sleep(100);
		}
	}

	private long countDups() {
		return entityManager.createQuery(
				"select t.orderId from Trade t group by t.orderId having count(t) > 1", Long.class)
			.getResultList()
			.size();
	}

	private long countUnsettled() {
		Long n = jdbc.queryForObject(
			"SELECT COUNT(*) FROM orders WHERE order_status = ?", Long.class, OrderStatus.COMPLETED.name());
		return n == null ? -1L : n;
	}

	private void awaitSettled(List<Long> orderIds, long timeoutMs) throws InterruptedException {
		for (Long id : orderIds) {
			if (!awaitOrderSettled(id, timeoutMs)) {
				throw new AssertionError("timeout SETTLE orderId=" + id);
			}
		}
	}

	private boolean awaitOrderSettled(long orderId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			boolean ok = tradeRepository.countByOrderId(orderId) >= 1
				&& orderRepository.findById(orderId).map(o -> o.getOrderStatus() == OrderStatus.SETTLE).orElse(false);
			if (ok) {
				return true;
			}
			TimeUnit.MILLISECONDS.sleep(20);
		}
		return false;
	}

	private static Map<String, Object> merge(Map<String, Object> a, Map<String, Object> b) {
		Map<String, Object> m = new LinkedHashMap<>(a);
		m.putAll(b);
		return m;
	}

	private static final class SmokeSeed {
		Account account;
		final List<Stock> stocks = new ArrayList<>();
		final Map<Long, List<Order>> ordersByStock = new LinkedHashMap<>();
		final Map<Long, List<Long>> matching = new LinkedHashMap<>();
	}

	private static final class AtomicStop {
		volatile boolean stop;
	}
}
