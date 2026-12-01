package com.example.mockstalk.domain.trade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.common.scheduled.scheduler;
import com.example.mockstalk.domain.account.entity.Account;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.order.cache.CompleteOrderRedisCache;
import com.example.mockstalk.domain.order.entity.Order;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.order.repository.OrderRepository;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.stock.entity.StockStatus;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.listener.StockPriceListener;
import com.example.mockstalk.domain.trade.repository.TradeRepository;
import com.example.mockstalk.domain.user.entity.User;
import com.example.mockstalk.domain.user.entity.UserRole;
import com.example.mockstalk.domain.user.repository.UserRepository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/**
 * REAL broker {@code @RabbitListener} redelivery IT (Testcontainers RabbitMQ).
 * <p>
 * Test-only failure injection on {@link StockPriceListener}: first delivery throws → AUTO ack
 * does not ack → {@code defaultRequeueRejected=true} requeues → second delivery settles.
 * Does <strong>not</strong> change TradeService settle min-diff.
 */
@Tag("account-lock-it")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("account-lock-it")
@Testcontainers(disabledWithoutDocker = true)
class StockPriceListenerRedeliveryIT {

	private static final BigDecimal LIMIT = new BigDecimal("10000");
	private static final BigDecimal TICK = new BigDecimal("9900");

	@Container
	static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
		.withDatabaseName("mockstalk_listener_it")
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

	@MockitoSpyBean
	private StockPriceListener stockPriceListener;

	@Autowired
	private RabbitTemplate rabbitTemplate;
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
	private CompleteOrderRedisCache completeOrderRedisCache;
	@PersistenceContext
	private EntityManager entityManager;

	private final AtomicInteger listenerDeliveries = new AtomicInteger();

	@BeforeEach
	void setUp() {
		tradeRepository.deleteAll();
		orderRepository.deleteAll();
		accountRepository.deleteAll();
		stockRepository.deleteAll();
		userRepository.deleteAll();
		entityManager.clear();

		listenerDeliveries.set(0);
		doAnswer(inv -> {
			int n = listenerDeliveries.incrementAndGet();
			if (n == 1) {
				throw new IllegalStateException("test-only first @RabbitListener delivery failure");
			}
			return inv.callRealMethod();
		}).when(stockPriceListener).onPriceUpdated(any(StockPriceEventDto.class));
	}

	@Test
	@DisplayName("REAL broker: first listener throw → redelivery → Trade 1 / SETTLE / dup 0")
	void firstDeliveryThrows_thenRedeliverySettlesOnce() throws Exception {
		Seed seed = seedLimitBuy();
		completeOrderRedisCache.add(seed.order);

		String eventId = "listener-redelivery-" + UUID.randomUUID();
		StockPriceEventDto event = new StockPriceEventDto(
			seed.stock.getId(),
			seed.stock.getStockCode(),
			TICK,
			eventId,
			Instant.parse("2026-12-01T03:00:00Z"));

		rabbitTemplate.convertAndSend(RabbitConfig.EXCHANGE_NAME, RabbitConfig.ROUTING_KEY, event);

		awaitSettled(seed.order.getId(), 45_000L);

		assertThat(listenerDeliveries.get())
			.as("first throw + successful redelivery")
			.isEqualTo(2);
		assertThat(tradeRepository.count()).isEqualTo(1);
		assertThat(tradeRepository.countByOrderId(seed.order.getId())).isEqualTo(1);
		assertThat(orderRepository.findById(seed.order.getId()).orElseThrow().getOrderStatus())
			.isEqualTo(OrderStatus.SETTLE);

		// Same eventId published again after success must not create a second Trade
		rabbitTemplate.convertAndSend(RabbitConfig.EXCHANGE_NAME, RabbitConfig.ROUTING_KEY,
			new StockPriceEventDto(seed.stock.getId(), seed.stock.getStockCode(), TICK, eventId,
				Instant.parse("2026-12-01T03:00:01Z")));
		Thread.sleep(2_000L);
		assertThat(tradeRepository.count()).isEqualTo(1);
		assertThat(tradeRepository.countByOrderId(seed.order.getId())).isEqualTo(1);
	}

	private void awaitSettled(Long orderId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			if (tradeRepository.countByOrderId(orderId) >= 1
				&& orderRepository.findById(orderId).map(o -> o.getOrderStatus() == OrderStatus.SETTLE).orElse(false)) {
				return;
			}
			TimeUnit.MILLISECONDS.sleep(200);
		}
		throw new AssertionError(
			"timed out waiting for settle; deliveries=" + listenerDeliveries.get()
				+ " trades=" + tradeRepository.count()
				+ " order=" + orderRepository.findById(orderId).map(Order::getOrderStatus).orElse(null));
	}

	private Seed seedLimitBuy() {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("listener-it-" + suffix + "@example.com")
			.password("pw")
			.nickname("listener-it-" + suffix)
			.walletAddress("wallet-l-" + suffix)
			.userRole(UserRole.USER)
			.build());
		Stock stock = stockRepository.save(Stock.builder()
			.stockName("Listener IT " + suffix)
			.stockCode("R" + suffix)
			.stockStatus(StockStatus.ACTIVE)
			.build());
		Account account = accountRepository.save(Account.builder()
			.accountName("listener-acct")
			.password("pw")
			.initialBalance(new BigDecimal("1000000"))
			.currentBalance(new BigDecimal("1000000"))
			.isActive(true)
			.user(user)
			.build());
		Order order = orderRepository.save(Order.builder()
			.account(account)
			.stock(stock)
			.quantity(1L)
			.price(LIMIT)
			.totalPrice(LIMIT)
			.type(Type.LIMIT_BUY)
			.orderStatus(OrderStatus.COMPLETED)
			.build());
		return new Seed(stock, order);
	}

	private record Seed(Stock stock, Order order) {
	}
}
