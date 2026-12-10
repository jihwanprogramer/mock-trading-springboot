package com.example.mockstalk.domain.trade.compare;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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
import org.springframework.jdbc.core.JdbcTemplate;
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

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.common.scheduled.scheduler;
import com.example.mockstalk.common.websocket.KoreaWebSocketClient;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.holdings.repository.HoldingsRepository;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.trade.service.TradeService;
import com.example.mockstalk.domain.trade.timing.EventSettleTimingProbe;
import com.example.mockstalk.domain.user.repository.UserRepository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;

/**
 * Portfolio-scale Scheduler vs Rabbit validation (10k pilot → optional 100k).
 * Reuses {@link LegacySettleSchedulerReplica}; does not modify prod P1/P2/lock/settle.
 * <p>
 * Setup/seed time is recorded but excluded from scenario metric windows.
 */
@Tag("account-lock-it")
@Tag("scheduler-vs-rabbit-large")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("account-lock-it")
@Testcontainers(disabledWithoutDocker = true)
class SchedulerVsRabbitLargeScaleIT {

	private static final int STOCKS = Integer.getInteger("compare.stocks", 30);
	private static final int ORDER_COUNT = Integer.getInteger("compare.orderCount", 10_000);
	private static final int REPEATS = Integer.getInteger("compare.repeats", 3);
	private static final long WINDOW_SECONDS = Long.getLong("compare.windowSeconds", 60L);
	private static final long OVERLOAD_TICK_MS = Long.getLong("compare.overloadTickMs", 30_000L);
	private static final long OVERLOAD_QUEUE = Long.getLong("compare.overloadQueue", 1_000L);
	private static final double OVERLOAD_HEAP_PCT = Double.parseDouble(
		System.getProperty("compare.overloadHeapPct", "90"));
	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	private static final DateTimeFormatter TS =
		DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(SEOUL);

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_ls_cmp")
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
	private final List<String> overloadEvents = new ArrayList<>();
	private LegacySettleSchedulerReplica replica;
	private LargeScaleSeed seeder;
	private RabbitAdmin rabbitAdmin;
	private JdbcTemplate jdbc;
	private Path reportDir;
	private String runStamp;
	private boolean abortScale;

	@BeforeEach
	void setUp() throws Exception {
		wipeDbAndRedisKeys();
		replica = new LegacySettleSchedulerReplica(orderRepository, redisTemplate, tradeService);
		seeder = new LargeScaleSeed(userRepository, accountRepository, stockRepository, dataSource, redisTemplate);
		rabbitAdmin = new RabbitAdmin(rabbitConnectionFactory);
		jdbc = new JdbcTemplate(dataSource);
		runStamp = TS.format(Instant.now()).replace(':', '-');
		reportDir = Path.of("build", "reports", "scheduler-vs-rabbit-large");
		Files.createDirectories(reportDir);
		abortScale = false;
	}

	@Test
	@DisplayName("Large-scale Scheduler vs Rabbit suite (pilot/extend via -PcompareOrderCount)")
	void runLargeScaleSuite() throws Exception {
		runSuite(true);
	}

	/**
	 * Rabbit-only large-scale validation (no Scheduler ticks). Used for 100k after Scheduler
	 * overload stop — preserves prior Scheduler result; does not re-run Scheduler.
	 */
	@Test
	@Tag("scheduler-vs-rabbit-rabbit-only")
	@DisplayName("Rabbit-only large-scale suite (no Scheduler; -PcompareOrderCount=100000)")
	void runRabbitOnlySuite() throws Exception {
		runSuite(false);
	}

	private void runSuite(boolean includeScheduler) throws Exception {
		System.out.printf(
			"LARGE_START rabbitOnly=%s orderCount=%d stocks=%d repeats=%d windowSec=%d stamp=%s Asia/Seoul head=81d3b8f7%n",
			!includeScheduler, ORDER_COUNT, STOCKS, REPEATS, WINDOW_SECONDS, runStamp);

		assertThat(ORDER_COUNT).isGreaterThanOrEqualTo(STOCKS);

		LargeScaleSeed.SeedResult seed = seeder.seed(STOCKS, ORDER_COUNT);
		System.out.printf("LARGE_SEED seedMs=%d inserted=%d redisCached=%d matchable=%d (EXCLUDED from metrics)%n",
			seed.seedMs(), seed.inserted(), seed.redisCached(), seed.matchableTotal());
		assertThat(seed.inserted()).isEqualTo(ORDER_COUNT);
		warmup(seed, includeScheduler);

		l01_idle(seed, includeScheduler);
		if (!abortScale) {
			l02_continuous(seed, 1, includeScheduler);
		}
		if (!abortScale) {
			l02_continuous(seed, 5, includeScheduler);
		}
		if (!abortScale) {
			l02_continuous(seed, 30, includeScheduler);
		}
		if (!abortScale) {
			l03_reactivity(seed, includeScheduler);
		}
		if (!abortScale) {
			l04_asyncSeparation(seed);
		}

		writeReports(seed, includeScheduler);
		System.out.printf("LARGE_DONE rabbitOnly=%s results=%d abort=%s overloads=%d dir=%s%n",
			!includeScheduler, rows.size(), abortScale, overloadEvents.size(), reportDir.toAbsolutePath());
		assertThat(rows).isNotEmpty();
	}

	/** L01 Idle 60s — no price change. */
	private void l01_idle(LargeScaleSeed.SeedResult seed, boolean includeScheduler) throws Exception {
		String scenario = "L01_idle_" + WINDOW_SECONDS + "s_orders" + ORDER_COUNT;
		for (int r = 1; r <= REPEATS && !abortScale; r++) {
			resetPricesUnmet(seed);
			drainQueue();

			if (includeScheduler) {
				replica.resetCounters();
				RuntimeSampler rtSched = new RuntimeSampler();
				rtSched.markStart();
				Statistics statsSched = stats();
				statsSched.clear();
				long expectedTicks = WINDOW_SECONDS;
				long startSched = System.nanoTime();
				long deadlineSched = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
				boolean overloaded = false;
				while (System.currentTimeMillis() < deadlineSched) {
					long tickNs = replica.tick();
					long tickMs = tickNs / 1_000_000L;
					if (tickMs >= OVERLOAD_TICK_MS || rtSched.heapUsedPct() >= OVERLOAD_HEAP_PCT) {
						overloaded = true;
						recordOverload("L01-SCHEDULER-r" + r, "tickMs=" + tickMs + " heapPct=" + rtSched.heapUsedPct());
						break;
					}
					long sleep = Math.min(LegacySettleSchedulerReplica.INTERVAL_MS,
						Math.max(0L, deadlineSched - System.currentTimeMillis()));
					if (sleep > 0) {
						TimeUnit.MILLISECONDS.sleep(sleep);
					}
				}
				long wallMsSched = (System.nanoTime() - startSched) / 1_000_000L;
				long missed = Math.max(0L, expectedTicks - replica.getTickCount());
				record(scenario, "SCHEDULER", r, wallMsSched, statsSched, replica, 0, 0, 0, null,
					merge(rtSched.snapshotDelta(), Map.of(
						"expectedTicks", expectedTicks,
						"missedTicks", missed,
						"scanQueryMs", replica.getScanQueryMs(),
						"tickWallMs", replica.getTickWallMs(),
						"maxTickMs", replica.getMaxTickMs(),
						"overloaded", overloaded,
						"seedExcludedMs", seed.seedMs())));
				if (overloaded) {
					abortScale = true;
					return;
				}
			}

			// Rabbit idle
			Statistics stats = stats();
			stats.clear();
			RuntimeSampler rt = new RuntimeSampler();
			rt.markStart();
			long start = System.nanoTime();
			long deadline = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
			long maxQ = 0;
			while (System.currentTimeMillis() < deadline) {
				maxQ = Math.max(maxQ, queueDepth());
				if (rt.heapUsedPct() >= OVERLOAD_HEAP_PCT) {
					recordOverload("L01-RABBIT-r" + r, "heapPct=" + rt.heapUsedPct());
					abortScale = true;
					break;
				}
				TimeUnit.MILLISECONDS.sleep(200);
			}
			long wallMs = (System.nanoTime() - start) / 1_000_000L;
			record(scenario, "RABBIT", r, wallMs, stats, null, 0, tradeRepository.count(), countDups(), null,
				merge(rt.snapshotDelta(), Map.of(
					"maxQueueDepth", maxQ,
					"ordersExamined", 0,
					"fullScanSelectCount", 0,
					"seedExcludedMs", seed.seedMs(),
					"note", "no price ticks; rabbit-only idle")));
		}
	}

	/** L02 Continuous aggregate price-change rate across 30 stocks (unmet band — no settle-all). */
	private void l02_continuous(LargeScaleSeed.SeedResult seed, int changesPerSec, boolean includeScheduler)
		throws Exception {
		String scenario = "L02_rate_" + changesPerSec + "ps_orders" + ORDER_COUNT;
		for (int r = 1; r <= REPEATS && !abortScale; r++) {
			resetPricesUnmet(seed);
			drainQueue();

			if (includeScheduler) {
				replica.resetCounters();
				RuntimeSampler rtSched = new RuntimeSampler();
				rtSched.markStart();
				Statistics statsSched = stats();
				statsSched.clear();
				AtomicBoolean stopSched = new AtomicBoolean(false);
				AtomicLong priceFlipsSched = new AtomicLong();
				Thread priceDriver = startPriceFlipper(seed, changesPerSec, stopSched, priceFlipsSched, false);
				long startSched = System.nanoTime();
				long deadlineSched = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
				boolean overloaded = false;
				while (System.currentTimeMillis() < deadlineSched) {
					long tickMs = replica.tick() / 1_000_000L;
					if (tickMs >= OVERLOAD_TICK_MS || rtSched.heapUsedPct() >= OVERLOAD_HEAP_PCT) {
						overloaded = true;
						recordOverload("L02-SCHEDULER-" + changesPerSec + "r" + r,
							"tickMs=" + tickMs + " heapPct=" + rtSched.heapUsedPct());
						break;
					}
					long sleep = Math.min(LegacySettleSchedulerReplica.INTERVAL_MS,
						Math.max(0L, deadlineSched - System.currentTimeMillis()));
					if (sleep > 0) {
						TimeUnit.MILLISECONDS.sleep(sleep);
					}
				}
				stopSched.set(true);
				priceDriver.join(5_000L);
				long wallMsSched = (System.nanoTime() - startSched) / 1_000_000L;
				long missed = Math.max(0L, WINDOW_SECONDS - replica.getTickCount());
				record(scenario, "SCHEDULER", r, wallMsSched, statsSched, replica, 0, replica.getSettleSuccess(),
					countDups(), null,
					merge(rtSched.snapshotDelta(), Map.of(
						"targetChangesPerSec", changesPerSec,
						"priceFlips", priceFlipsSched.get(),
						"missedTicks", missed,
						"scanQueryMs", replica.getScanQueryMs(),
						"maxTickMs", replica.getMaxTickMs(),
						"overloaded", overloaded)));
				if (overloaded) {
					abortScale = true;
					return;
				}
			}

			// Rabbit path at same aggregate change rate
			resetPricesUnmet(seed);
			drainQueue();
			EventSettleTimingProbe.enable();
			Statistics stats = stats();
			stats.clear();
			RuntimeSampler rt = new RuntimeSampler();
			rt.markStart();
			AtomicBoolean stop = new AtomicBoolean(false);
			AtomicLong priceFlips = new AtomicLong();
			AtomicLong publishOk = new AtomicLong();
			AtomicLong maxQueue = new AtomicLong();
			long start = System.nanoTime();
			final long rabbitDeadline = System.currentTimeMillis() + WINDOW_SECONDS * 1000L;
			final int repeatIdx = r;
			final int rate = changesPerSec;
			Thread rabbitDriver = new Thread(() -> {
				long intervalNs = 1_000_000_000L / Math.max(1, rate);
				int idx = 0;
				boolean hi = false;
				long next = System.nanoTime();
				while (!stop.get() && System.currentTimeMillis() < rabbitDeadline) {
					Stock stock = seed.stocks().get(idx % seed.stocks().size());
					idx++;
					String price = hi ? LargeScaleSeed.CHANGE_PRICE_HI : LargeScaleSeed.CHANGE_PRICE_LO;
					hi = !hi;
					if (koreaWebSocketClient.processPriceTick(stock.getStockCode(), price)) {
						publishOk.incrementAndGet();
					}
					priceFlips.incrementAndGet();
					maxQueue.accumulateAndGet(queueDepth(), Math::max);
					if (maxQueue.get() >= OVERLOAD_QUEUE) {
						recordOverload("L02-RABBIT-" + rate + "r" + repeatIdx, "queueDepth=" + maxQueue.get());
						stop.set(true);
						break;
					}
					next += intervalNs;
					long sleepNs = next - System.nanoTime();
					if (sleepNs > 0) {
						try {
							TimeUnit.NANOSECONDS.sleep(sleepNs);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							return;
						}
					}
				}
			}, "rabbit-rate-" + changesPerSec);
			rabbitDriver.start();
			rabbitDriver.join(WINDOW_SECONDS * 1000L + 30_000L);
			stop.set(true);
			TimeUnit.SECONDS.sleep(2); // drain listener
			long wallMs = (System.nanoTime() - start) / 1_000_000L;
			boolean qOver = maxQueue.get() >= OVERLOAD_QUEUE;
			long examined = sumProbeCached(seed);
			record(scenario, "RABBIT", r, wallMs, stats, null, publishOk.get(), tradeRepository.count(), countDups(), null,
				merge(rt.snapshotDelta(), Map.of(
					"targetChangesPerSec", changesPerSec,
					"priceFlips", priceFlips.get(),
					"publishOk", publishOk.get(),
					"maxQueueDepth", maxQueue.get(),
					"queueLeft", queueDepth(),
					"ordersExaminedProbeSum", examined,
					"overloaded", qOver)));
			EventSettleTimingProbe.disable();
			if (qOver) {
				abortScale = true;
			}
		}
	}

	/** L03 Reactivity — randomized change timing → SETTLE latency distribution. */
	private void l03_reactivity(LargeScaleSeed.SeedResult seed, boolean includeScheduler) throws Exception {
		String scenario = "L03_reactivity_orders" + ORDER_COUNT;
		int samplesPerRepeat = 12;
		for (int r = 1; r <= REPEATS && !abortScale; r++) {
			List<Long> schedLat = new ArrayList<>();
			List<Long> rabbitLat = new ArrayList<>();
			int schedSuccess = 0;
			int schedMiss = 0;
			int rabbitSuccess = 0;
			int rabbitFail = 0;
			Random rnd = new Random(42L + r);

			if (includeScheduler) {
				for (int s = 0; s < samplesPerRepeat; s++) {
					Stock target = seed.stocks().get(s % seed.stocks().size());
					Long orderId = seed.matchableByStock().get(target.getId()).get(0);
					restoreMatchableOrder(target, orderId);
					replica.resetCounters();
					AtomicBoolean stop = new AtomicBoolean(false);
					final int sampleIdx = s;
					final int repeatNo = r;
					Thread loop = new Thread(() -> {
						try {
							while (!stop.get()) {
								long tickMs = replica.tick() / 1_000_000L;
								if (tickMs >= OVERLOAD_TICK_MS) {
									recordOverload("L03-SCHEDULER-r" + repeatNo + "s" + sampleIdx, "tickMs=" + tickMs);
									stop.set(true);
									abortScale = true;
									return;
								}
								TimeUnit.MILLISECONDS.sleep(LegacySettleSchedulerReplica.INTERVAL_MS);
							}
						} catch (InterruptedException ie) {
							Thread.currentThread().interrupt();
						}
					}, "l03-sched");
					loop.setDaemon(true);
					loop.start();
					long offset = 50 + rnd.nextInt(900);
					TimeUnit.MILLISECONDS.sleep(offset);
					long t0 = System.nanoTime();
					redisTemplate.opsForValue().set("stockPrice::" + target.getStockCode(), LargeScaleSeed.MATCH_PRICE);
					boolean ok = awaitOrderSettled(orderId, 15_000L);
					long lat = (System.nanoTime() - t0) / 1_000_000L;
					stop.set(true);
					loop.join(5_000L);
					if (ok) {
						schedSuccess++;
						schedLat.add(lat);
					} else {
						schedMiss++;
					}
					if (abortScale) {
						break;
					}
				}
			}

			// Rabbit samples
			for (int s = 0; s < samplesPerRepeat && !abortScale; s++) {
				Stock target = seed.stocks().get(s % seed.stocks().size());
				Long orderId = seed.matchableByStock().get(target.getId()).get(0);
				restoreMatchableOrder(target, orderId);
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
					rabbitSuccess++;
					rabbitLat.add(lat);
				} else {
					rabbitFail++;
				}
			}

			if (includeScheduler) {
				recordLatency(scenario, "SCHEDULER", r, schedLat, schedSuccess, schedMiss, samplesPerRepeat,
					Map.of("randomOffset", true, "unsettledAtEnd", countUnsettled(), "dup", countDups()));
			}
			recordLatency(scenario, "RABBIT", r, rabbitLat, rabbitSuccess, rabbitFail, samplesPerRepeat,
				Map.of("randomOffset", true, "unsettledAtEnd", countUnsettled(), "dup", countDups(),
					"queueLeft", queueDepth()));
		}
	}

	/**
	 * L04 Async separation — test-only sync-in-WS settle vs real Rabbit path.
	 * Separates “event-driven (remove scheduler)” from “async queue (introduce Rabbit)”.
	 */
	private void l04_asyncSeparation(LargeScaleSeed.SeedResult seed) throws Exception {
		String scenario = "L04_async_sep_orders" + ORDER_COUNT;
		int ticks = 20;
		for (int r = 1; r <= REPEATS && !abortScale; r++) {
			// SYNC-IN-WS (test-only): change-gate + inline onPriceUpdated on caller thread
			seeder.clearAllPrices(seed.stocks());
			for (Stock st : seed.stocks()) {
				seeder.seedRedisMapping(st);
			}
			Stock target = seed.stocks().get(0);
			List<Long> ingestMs = new ArrayList<>();
			long blockedDuringSettle = 0;
			long tAll = System.nanoTime();
			for (int i = 0; i < ticks; i++) {
				// Keep prices in unmet band (10500–10549): > BUY@9000 and < SELL@12000
				String price = Integer.toString(10_500 + (i % 50));
				long t0 = System.nanoTime();
				boolean progressed = syncInWsTick(target, price);
				long took = (System.nanoTime() - t0) / 1_000_000L;
				ingestMs.add(took);
				if (progressed && took > 5) {
					blockedDuringSettle++; // caller waited on settle/match work
				}
			}
			long syncWall = (System.nanoTime() - tAll) / 1_000_000L;
			double syncTps = ticks * 1000.0 / Math.max(1, syncWall);
			record(scenario, "SYNC_IN_WS", r, syncWall, stats(), null, 0, tradeRepository.count(), countDups(),
				latencyStats(ingestMs),
				Map.of(
					"ticks", ticks,
					"ticksPerSec", round2(syncTps),
					"ingestAvgMs", avg(ingestMs),
					"confirmWaitMs", 0,
					"callerBlockedTicks", blockedDuringSettle,
					"note", "test-only inline settle; not prod WS"));

			// RABBIT: real processPriceTick (confirm wait) — settle on listener
			seeder.clearAllPrices(seed.stocks());
			for (Stock st : seed.stocks()) {
				seeder.seedRedisMapping(st);
			}
			drainQueue();
			List<Long> rabbitIngestMs = new ArrayList<>();
			AtomicLong maxQ = new AtomicLong();
			tAll = System.nanoTime();
			for (int i = 0; i < ticks; i++) {
				String price = Integer.toString(11_500 - (i % 50)); // 11500–11451 still < SELL@12000, > BUY@9000
				long t0 = System.nanoTime();
				koreaWebSocketClient.processPriceTick(target.getStockCode(), price);
				rabbitIngestMs.add((System.nanoTime() - t0) / 1_000_000L);
				maxQ.accumulateAndGet(queueDepth(), Math::max);
			}
			long rabbitWall = (System.nanoTime() - tAll) / 1_000_000L;
			TimeUnit.SECONDS.sleep(2);
			double rabbitTps = ticks * 1000.0 / Math.max(1, rabbitWall);
			record(scenario, "RABBIT", r, rabbitWall, stats(), null, ticks, tradeRepository.count(), countDups(),
				latencyStats(rabbitIngestMs),
				Map.of(
					"ticks", ticks,
					"ticksPerSec", round2(rabbitTps),
					"ingestAvgMs", avg(rabbitIngestMs),
					"confirmWaitIncluded", true,
					"maxQueueDepth", maxQ.get(),
					"queueLeft", queueDepth(),
					"nextTickDuringSettle", "possible_after_confirm_listener_async",
					"note", "prod path; consumer=1"));
		}
	}

	/** Test-only sync ingest: Redis change-gate + inline TradeService (no Rabbit). */
	private boolean syncInWsTick(Stock stock, String price) {
		String key = "stockPrice::" + stock.getStockCode();
		Object previous = redisTemplate.opsForValue().get(key);
		String prev = previous == null ? null : String.valueOf(previous);
		if (prev != null && prev.equals(price)) {
			redisTemplate.opsForValue().set(key, price, Duration.ofMinutes(5));
			return false;
		}
		redisTemplate.opsForValue().set(key, price, Duration.ofMinutes(5));
		try {
			tradeService.onPriceUpdated(new StockPriceEventDto(
				stock.getId(), stock.getStockCode(), new BigDecimal(price),
				"sync-" + System.nanoTime(), Instant.now()));
		} catch (RuntimeException ex) {
			// Label and continue — unmet-band ticks must not abort the suite
			System.out.println("LARGE_SYNC_TICK_ERR stock=" + stock.getStockCode()
				+ " price=" + price + " err=" + ex.getClass().getSimpleName() + ": " + ex.getMessage());
			throw ex;
		}
		return true;
	}

	private Thread startPriceFlipper(LargeScaleSeed.SeedResult seed, int changesPerSec,
		AtomicBoolean stop, AtomicLong flips, boolean viaRabbit) {
		Thread t = new Thread(() -> {
			long intervalNs = 1_000_000_000L / Math.max(1, changesPerSec);
			int idx = 0;
			boolean hi = false;
			long next = System.nanoTime();
			while (!stop.get()) {
				Stock stock = seed.stocks().get(idx % seed.stocks().size());
				idx++;
				String price = hi ? LargeScaleSeed.CHANGE_PRICE_HI : LargeScaleSeed.CHANGE_PRICE_LO;
				hi = !hi;
				if (viaRabbit) {
					koreaWebSocketClient.processPriceTick(stock.getStockCode(), price);
				} else {
					redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), price);
				}
				flips.incrementAndGet();
				next += intervalNs;
				long sleepNs = next - System.nanoTime();
				if (sleepNs > 0) {
					try {
						TimeUnit.NANOSECONDS.sleep(sleepNs);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return;
					}
				}
			}
		}, "price-flip");
		t.setDaemon(true);
		t.start();
		return t;
	}

	private void warmup(LargeScaleSeed.SeedResult seed, boolean includeScheduler) throws Exception {
		// Excluded from metrics
		if (includeScheduler) {
			replica.resetCounters();
			replica.tick();
		}
		Stock s0 = seed.stocks().get(0);
		redisTemplate.delete("stockPrice::" + s0.getStockCode());
		koreaWebSocketClient.processPriceTick(s0.getStockCode(), LargeScaleSeed.IDLE_PRICE);
		TimeUnit.SECONDS.sleep(1);
		drainQueue();
		resetPricesUnmet(seed);
		replica.resetCounters();
		stats().clear();
	}

	private long sumProbeCached(LargeScaleSeed.SeedResult seed) {
		long sum = 0;
		for (Stock stock : seed.stocks()) {
			EventSettleTimingProbe.Sample sample = EventSettleTimingProbe.sample(stock.getId());
			if (sample != null) {
				sum += sample.cachedCount;
			}
		}
		return sum;
	}

	private void resetPricesUnmet(LargeScaleSeed.SeedResult seed) {
		seeder.setAllPrices(seed.stocks(), LargeScaleSeed.IDLE_PRICE);
	}

	private void restoreMatchableOrder(Stock stock, long orderId) {
		jdbc.update("DELETE FROM trade WHERE order_id = ?", orderId);
		jdbc.update("UPDATE orders SET order_status = ? WHERE id = ?",
			com.example.mockstalk.domain.order.entity.OrderStatus.COMPLETED.name(), orderId);
		entityManager.clear();
		// Ensure Redis list has the matchable DTO (idempotent-ish: push again)
		var dto = com.example.mockstalk.domain.order.entity.OrderCacheDto.builder()
			.orderId(orderId)
			.accountId(((Number)jdbc.queryForObject(
				"SELECT account_id FROM orders WHERE id = ?", Number.class, orderId)).longValue())
			.stockId(stock.getId())
			.quantity(1L)
			.price(LargeScaleSeed.BUY_MATCH)
			.totalPrice(LargeScaleSeed.BUY_MATCH)
			.type(com.example.mockstalk.domain.order.entity.Type.LIMIT_BUY)
			.status(com.example.mockstalk.domain.order.entity.OrderStatus.COMPLETED)
			.build();
		redisTemplate.opsForList().rightPush("completeOrders:" + stock.getId(), dto);
		redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), LargeScaleSeed.IDLE_PRICE);
	}

	private void wipeDbAndRedisKeys() {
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
			"SELECT COUNT(*) FROM orders WHERE order_status = ?", Long.class,
			com.example.mockstalk.domain.order.entity.OrderStatus.COMPLETED.name());
		return n == null ? -1L : n;
	}

	private boolean awaitOrderSettled(long orderId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			boolean ok = tradeRepository.countByOrderId(orderId) >= 1
				&& orderRepository.findById(orderId)
				.map(o -> o.getOrderStatus() == com.example.mockstalk.domain.order.entity.OrderStatus.SETTLE)
				.orElse(false);
			if (ok) {
				return true;
			}
			TimeUnit.MILLISECONDS.sleep(20);
		}
		return false;
	}

	private void recordOverload(String where, String detail) {
		String msg = where + " | " + detail;
		overloadEvents.add(msg);
		System.out.println("LARGE_OVERLOAD " + msg);
	}

	private void record(String scenario, String side, int repeat, long wallMs, Statistics stats,
		LegacySettleSchedulerReplica rep, long publish, long settleOk, long dup,
		Map<String, Long> latency, Map<String, Object> extras) {
		long sql = stats == null ? -1L : stats.getQueryExecutionCount();
		long fullScan = rep == null ? 0L : rep.getFullScanSelectCount();
		long examined = rep == null ? -1L : rep.getOrdersExamined();
		Long avg = latency == null ? null : latency.get("avg");
		Long p95 = latency == null ? null : latency.get("p95");
		Long max = latency == null ? null : latency.get("max");
		ComparisonMetrics m = new ComparisonMetrics(
			scenario, side, repeat, wallMs, sql, fullScan, examined, publish, settleOk, dup,
			avg, p95, max, extras);
		rows.add(m);
		System.out.println("LARGE_ROW " + m.toJsonLine());
	}

	private void recordLatency(String scenario, String side, int repeat, List<Long> samples,
		int success, int failOrMiss, int attempted, Map<String, Object> extras) {
		Map<String, Object> ex = new LinkedHashMap<>(extras);
		ex.put("sampleN", samples.size());
		ex.put("success", success);
		ex.put("failOrMiss", failOrMiss);
		ex.put("attempted", attempted);
		ex.put("rawMs", samples.toString());
		Map<String, Long> lat = latencyStats(samples);
		if (lat.containsKey("p50")) {
			ex.put("latencyP50Ms", lat.get("p50"));
		}
		if (lat.containsKey("p99")) {
			ex.put("latencyP99Ms", lat.get("p99"));
		}
		record(scenario, side, repeat, samples.stream().mapToLong(Long::longValue).sum(),
			null, null, side.startsWith("R") ? success : 0, success, countDups(), lat, ex);
	}

	private static Map<String, Long> latencyStats(List<Long> samples) {
		if (samples == null || samples.isEmpty()) {
			return Map.of();
		}
		List<Long> sorted = ComparisonMetrics.sortedCopy(samples);
		Map<String, Long> m = new LinkedHashMap<>();
		m.put("avg", Math.round(samples.stream().mapToLong(Long::longValue).average().orElse(0)));
		m.put("p50", ComparisonMetrics.percentile(sorted, 0.50));
		m.put("p95", ComparisonMetrics.percentile(sorted, 0.95));
		m.put("p99", ComparisonMetrics.percentile(sorted, 0.99));
		m.put("max", sorted.get(sorted.size() - 1));
		return m;
	}

	private static double avg(List<Long> values) {
		return values.stream().mapToLong(Long::longValue).average().orElse(0);
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}

	private static Map<String, Object> merge(Map<String, Object> a, Map<String, Object> b) {
		Map<String, Object> m = new LinkedHashMap<>(a);
		m.putAll(b);
		return m;
	}

	private void writeReports(LargeScaleSeed.SeedResult seed, boolean includeScheduler) throws Exception {
		String prefix = includeScheduler ? "large-" : "rabbit-only-";
		Path jsonl = reportDir.resolve(prefix + ORDER_COUNT + "-" + runStamp + ".jsonl");
		Path md = reportDir.resolve(prefix + ORDER_COUNT + "-" + runStamp + ".md");
		Path grafana = reportDir.resolve(prefix + ORDER_COUNT + "-" + runStamp + "-grafana.csv");
		StringBuilder json = new StringBuilder();
		for (ComparisonMetrics m : rows) {
			json.append(m.toJsonLine()).append('\n');
		}
		Files.writeString(jsonl, json.toString(), StandardCharsets.UTF_8);

		StringBuilder csv = new StringBuilder();
		csv.append("scenario,side,repeat,wallMs,sqlSelectCount,fullScanSelectCount,ordersExamined,publishCount,settleSuccess,duplicateSettles,latencyAvgMs,latencyP95Ms,latencyMaxMs\n");
		for (ComparisonMetrics m : rows) {
			csv.append(m.scenario).append(',')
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
		Files.writeString(grafana, csv.toString(), StandardCharsets.UTF_8);

		StringBuilder mdBody = new StringBuilder();
		mdBody.append(includeScheduler ? "# Large-scale harness raw\n\n" : "# Rabbit-only large-scale harness raw\n\n");
		mdBody.append("- stamp: ").append(runStamp).append(" Asia/Seoul\n");
		mdBody.append("- rabbitOnly: ").append(!includeScheduler).append('\n');
		mdBody.append("- orderCount: ").append(ORDER_COUNT).append(" stocks: ").append(STOCKS).append('\n');
		mdBody.append("- seedMs (excluded): ").append(seed.seedMs()).append('\n');
		mdBody.append("- abortScale: ").append(abortScale).append('\n');
		mdBody.append("- overloads: ").append(overloadEvents).append("\n\n");
		mdBody.append("| scenario | side | repeat | wallMs | sql | fullScan | examined | publish | settle | dup | latAvg | latP95 | latMax |\n");
		mdBody.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
		for (ComparisonMetrics m : rows) {
			mdBody.append('|').append(m.scenario).append('|').append(m.side).append('|')
				.append(m.repeatIndex).append('|').append(m.wallMs).append('|')
				.append(m.sqlSelectCount).append('|').append(m.fullScanSelectCount).append('|')
				.append(m.ordersExamined).append('|').append(m.publishCount).append('|')
				.append(m.settleSuccess).append('|').append(m.duplicateSettles).append('|')
				.append(nullToDash(m.latencyAvgMs)).append('|')
				.append(nullToDash(m.latencyP95Ms)).append('|')
				.append(nullToDash(m.latencyMaxMs)).append("|\n");
		}
		Files.writeString(md, mdBody.toString(), StandardCharsets.UTF_8);
		System.out.println("LARGE_REPORT jsonl=" + jsonl.toAbsolutePath());
		System.out.println("LARGE_REPORT grafanaCsv=" + grafana.toAbsolutePath());
	}

	private static String nullToDash(Long v) {
		return v == null ? "-" : v.toString();
	}
}
