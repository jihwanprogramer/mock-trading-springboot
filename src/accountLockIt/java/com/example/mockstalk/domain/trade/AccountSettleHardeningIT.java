package com.example.mockstalk.domain.trade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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

import com.example.mockstalk.common.error.CustomRuntimeException;
import com.example.mockstalk.common.error.ExceptionCode;
import com.example.mockstalk.common.scheduled.scheduler;
import com.example.mockstalk.domain.account.entity.Account;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.holdings.entity.Holdings;
import com.example.mockstalk.domain.holdings.repository.HoldingsRepository;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.stock.entity.StockStatus;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.trade.service.TradeService;
import com.example.mockstalk.domain.user.entity.User;
import com.example.mockstalk.domain.user.entity.UserRole;
import com.example.mockstalk.domain.user.repository.UserRepository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/**
 * Account-scoped Redisson lock + duplicate-settle hardening integration tests.
 */
@Tag("account-lock-it")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("account-lock-it")
@Testcontainers(disabledWithoutDocker = true)
class AccountSettleHardeningIT {

	private static final BigDecimal PRICE = new BigDecimal("10000");

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_lock_it")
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
	private TradeService tradeService;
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
	@PersistenceContext
	private EntityManager entityManager;

	@BeforeEach
	void wipe() {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		holdingsRepository.deleteAll();
		accountRepository.deleteAll();
		stockRepository.deleteAll();
		userRepository.deleteAll();
		entityManager.clear();
	}

	@Test
	@DisplayName("same account: concurrent settles serialize; holdings/trades/orders consistent")
	void sameAccountConcurrentSettles() throws Exception {
		Seed seed = seedAccounts(1, 20);
		Account account = seed.accounts.get(0);
		Stock stock = seed.stock;

		ExecutorService pool = Executors.newFixedThreadPool(8);
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger ok = new AtomicInteger();
		List<Future<?>> futures = new ArrayList<>();
		for (Order order : seed.orders) {
			futures.add(pool.submit(() -> {
				start.await();
				tradeService.tradeOrder(order, stock, PRICE);
				ok.incrementAndGet();
				return null;
			}));
		}
		start.countDown();
		for (Future<?> f : futures) {
			f.get(60, TimeUnit.SECONDS);
		}
		pool.shutdown();
		assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

		assertEquals(20, ok.get());
		assertEquals(20, orderRepository.findAll().stream().filter(o -> o.getOrderStatus() == OrderStatus.SETTLE).count());
		assertEquals(20, tradeRepository.count());
		assertEquals(0, countDuplicateTradeOrders());
		Holdings holdings = holdingsRepository.findByAccountAndStock(account, stock).orElseThrow();
		assertEquals(20L, holdings.getQuantity());
	}

	@Test
	@DisplayName("multi account: concurrent settles across accounts all succeed")
	void multiAccountConcurrentSettles() throws Exception {
		Seed seed = seedAccounts(4, 16); // 4 each
		Stock stock = seed.stock;

		ExecutorService pool = Executors.newFixedThreadPool(8);
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger ok = new AtomicInteger();
		List<Future<?>> futures = new ArrayList<>();
		for (Order order : seed.orders) {
			futures.add(pool.submit(() -> {
				start.await();
				tradeService.tradeOrder(order, stock, PRICE);
				ok.incrementAndGet();
				return null;
			}));
		}
		start.countDown();
		for (Future<?> f : futures) {
			f.get(60, TimeUnit.SECONDS);
		}
		pool.shutdown();
		assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

		assertEquals(16, ok.get());
		assertEquals(16, tradeRepository.count());
		assertEquals(0, countDuplicateTradeOrders());
		for (Account account : seed.accounts) {
			Account fresh = accountRepository.findById(account.getId()).orElseThrow();
			Holdings h = holdingsRepository.findByAccountAndStock(fresh, stock).orElseThrow();
			assertEquals(4L, h.getQuantity());
			assertEquals(4L, tradeRepository.countByAccountId(fresh.getId()));
		}
	}

	@Test
	@DisplayName("duplicate settle / redelivery: second call is idempotent rejection; one trade")
	void duplicateSettleDefense() {
		Seed seed = seedAccounts(1, 1);
		Order order = seed.orders.get(0);
		Stock stock = seed.stock;

		tradeService.tradeOrder(order, stock, PRICE);
		CustomRuntimeException second = assertThrows(CustomRuntimeException.class,
			() -> tradeService.tradeOrder(order, stock, PRICE));
		assertEquals(ExceptionCode.ORDER_ALREADY_COMPLETED, second.getExceptionCode());

		assertEquals(1, tradeRepository.count());
		assertEquals(1, tradeRepository.countByOrderId(order.getId()));
		assertEquals(OrderStatus.SETTLE, orderRepository.findById(order.getId()).orElseThrow().getOrderStatus());
	}

	@Test
	@DisplayName("exception rolls back order/trade; lock reacquired for next settle")
	void exceptionRollbackThenLockReacquire() {
		Seed seed = seedAccounts(1, 2);
		Account account = seed.accounts.get(0);
		Stock stock = seed.stock;
		Order sell = orderRepository.save(Order.builder()
			.account(account)
			.stock(stock)
			.quantity(1L)
			.price(PRICE)
			.totalPrice(PRICE)
			.type(Type.LIMIT_SELL)
			.orderStatus(OrderStatus.COMPLETED)
			.build());
		Order buy = seed.orders.get(0);

		CustomRuntimeException ex = assertThrows(CustomRuntimeException.class,
			() -> tradeService.tradeOrder(sell, stock, PRICE));
		assertEquals(ExceptionCode.HOLDINGS_NOT_FOUND, ex.getExceptionCode());
		assertEquals(OrderStatus.COMPLETED, orderRepository.findById(sell.getId()).orElseThrow().getOrderStatus());
		assertEquals(0, tradeRepository.countByOrderId(sell.getId()));

		// Lock must be free: subsequent buy on same account succeeds
		tradeService.tradeOrder(buy, stock, PRICE);
		assertEquals(OrderStatus.SETTLE, orderRepository.findById(buy.getId()).orElseThrow().getOrderStatus());
		assertEquals(1, tradeRepository.countByOrderId(buy.getId()));

		// And another buy also settles (reacquire again)
		Order buy2 = seed.orders.get(1);
		tradeService.tradeOrder(buy2, stock, PRICE);
		assertEquals(OrderStatus.SETTLE, orderRepository.findById(buy2.getId()).orElseThrow().getOrderStatus());
		Holdings holdings = holdingsRepository.findByAccountAndStock(account, stock).orElseThrow();
		assertEquals(2L, holdings.getQuantity());
	}

	@Test
	@DisplayName("balance / holdings / order / trade integrity after mixed settles")
	void integrityAfterSettles() {
		Seed seed = seedAccounts(1, 3);
		Account account = seed.accounts.get(0);
		BigDecimal balanceBefore = account.getCurrentBalance();
		Stock stock = seed.stock;

		for (Order order : seed.orders) {
			tradeService.tradeOrder(order, stock, PRICE);
		}

		Account after = accountRepository.findById(account.getId()).orElseThrow();
		assertEquals(0, balanceBefore.compareTo(after.getCurrentBalance()), "LIMIT_BUY settle does not debit here");
		Holdings holdings = holdingsRepository.findByAccountAndStock(after, stock).orElseThrow();
		assertEquals(3L, holdings.getQuantity());
		assertEquals(3, tradeRepository.count());
		assertEquals(3, orderRepository.findAll().stream().filter(o -> o.getOrderStatus() == OrderStatus.SETTLE).count());
		assertEquals(0, countDuplicateTradeOrders());
	}

	@Test
	@DisplayName("Stage C: BUY leaves balance unchanged; SELL credits after fee (account save only when mutated)")
	void buyNoAccountMutation_sellCreditsBalance() {
		Seed seed = seedAccounts(1, 2);
		Account account = seed.accounts.get(0);
		Stock stock = seed.stock;
		BigDecimal balanceBefore = account.getCurrentBalance();

		Order buy1 = seed.orders.get(0);
		tradeService.tradeOrder(buy1, stock, PRICE);
		Account afterBuy = accountRepository.findById(account.getId()).orElseThrow();
		assertEquals(0, balanceBefore.compareTo(afterBuy.getCurrentBalance()), "BUY settle must not change cash");
		Holdings afterBuyHoldings = holdingsRepository.findByAccountAndStock(afterBuy, stock).orElseThrow();
		assertEquals(1L, afterBuyHoldings.getQuantity());

		Order sell = orderRepository.save(Order.builder()
			.account(account)
			.stock(stock)
			.quantity(1L)
			.price(PRICE)
			.totalPrice(PRICE)
			.type(Type.LIMIT_SELL)
			.orderStatus(OrderStatus.COMPLETED)
			.build());
		tradeService.tradeOrder(sell, stock, PRICE);

		Account afterSell = accountRepository.findById(account.getId()).orElseThrow();
		BigDecimal fee = PRICE.multiply(BigDecimal.valueOf(0.0015));
		BigDecimal expected = balanceBefore.add(PRICE.subtract(fee));
		assertEquals(0, expected.compareTo(afterSell.getCurrentBalance()), "SELL must credit cash minus fee");
		Holdings afterSellHoldings = holdingsRepository.findByAccountAndStock(afterSell, stock).orElseThrow();
		assertEquals(0L, afterSellHoldings.getQuantity());
		assertEquals(OrderStatus.SETTLE, orderRepository.findById(sell.getId()).orElseThrow().getOrderStatus());
		assertEquals(2, tradeRepository.count());
		assertEquals(0, countDuplicateTradeOrders());
	}

	@Test
	@DisplayName("Stage C: focused BUY settle timing sample (tradeOrder wall, not bench.settle)")
	void focusedBuySettleTimingSample() {
		int n = 20;
		Seed seed = seedAccounts(1, n);
		Stock stock = seed.stock;

		long startNs = System.nanoTime();
		for (Order order : seed.orders) {
			tradeService.tradeOrder(order, stock, PRICE);
		}
		long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
		double avgMs = elapsedMs / (double)n;

		assertEquals(n, tradeRepository.count());
		assertEquals(0, countDuplicateTradeOrders());
		assertEquals(n, orderRepository.findAll().stream().filter(o -> o.getOrderStatus() == OrderStatus.SETTLE).count());
		System.out.printf(
			"StageC timing sample: buys=%d totalMs=%d avgTradeOrderMs=%.2f (includes outside findAccountId + lock + TX)%n",
			n, elapsedMs, avgMs);
	}

	private Seed seedAccounts(int accountCount, int totalOrders) {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("lock-it-" + suffix + "@example.com")
			.password("pw")
			.nickname("lock-it-" + suffix)
			.walletAddress("wallet-" + suffix)
			.userRole(UserRole.USER)
			.build());
		Stock stock = stockRepository.save(Stock.builder()
			.stockName("Lock IT " + suffix)
			.stockCode("L" + suffix)
			.stockStatus(StockStatus.ACTIVE)
			.build());

		List<Account> accounts = new ArrayList<>();
		int base = totalOrders / accountCount;
		int rem = totalOrders % accountCount;
		for (int a = 0; a < accountCount; a++) {
			int n = base + (a < rem ? 1 : 0);
			BigDecimal bal = PRICE.multiply(BigDecimal.valueOf(n + 50L));
			accounts.add(accountRepository.save(Account.builder()
				.accountName("acct-" + a)
				.password("pw")
				.initialBalance(bal)
				.currentBalance(bal)
				.isActive(true)
				.user(user)
				.build()));
		}

		List<Order> orders = new ArrayList<>();
		int idx = 0;
		int placed = 0;
		int quota = base + (0 < rem ? 1 : 0);
		for (int i = 0; i < totalOrders; i++) {
			if (placed >= quota && idx + 1 < accountCount) {
				idx++;
				placed = 0;
				quota = base + (idx < rem ? 1 : 0);
			}
			orders.add(orderRepository.save(Order.builder()
				.account(accounts.get(idx))
				.stock(stock)
				.quantity(1L)
				.price(PRICE)
				.totalPrice(PRICE)
				.type(Type.LIMIT_BUY)
				.orderStatus(OrderStatus.COMPLETED)
				.build()));
			placed++;
		}
		return new Seed(stock, accounts, orders);
	}

	private long countDuplicateTradeOrders() {
		return entityManager.createQuery(
				"select t.orderId from Trade t group by t.orderId having count(t) > 1", Long.class)
			.getResultList()
			.size();
	}

	private record Seed(Stock stock, List<Account> accounts, List<Order> orders) {
	}
}
