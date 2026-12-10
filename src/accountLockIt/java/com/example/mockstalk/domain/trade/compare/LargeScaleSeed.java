package com.example.mockstalk.domain.trade.compare;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.mockstalk.domain.account.entity.Account;
import com.example.mockstalk.domain.account.repository.AccountRepository;
import com.example.mockstalk.domain.order.entity.OrderCacheDto;
import com.example.mockstalk.domain.order.entity.OrderStatus;
import com.example.mockstalk.domain.order.entity.Type;
import com.example.mockstalk.domain.stock.entity.Stock;
import com.example.mockstalk.domain.stock.entity.StockStatus;
import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.user.entity.User;
import com.example.mockstalk.domain.user.entity.UserRole;
import com.example.mockstalk.domain.user.repository.UserRepository;

/**
 * Fast JDBC batch seed for large-scale Scheduler vs Rabbit comparison.
 * <p>
 * Layout: {@code stockCount} stocks, {@code orderCount} COMPLETED orders evenly distributed.
 * Majority unmet (LIMIT_BUY @9000 / LIMIT_SELL @12000). Few matchable LIMIT_BUY @10000 (one per stock).
 * Setup/warmup time is reported separately and must be excluded from scenario metrics.
 */
public final class LargeScaleSeed {

	public static final BigDecimal BUY_UNMET = new BigDecimal("9000");
	public static final BigDecimal SELL_UNMET = new BigDecimal("12000");
	public static final BigDecimal BUY_MATCH = new BigDecimal("10000");
	public static final String IDLE_PRICE = "11000";
	public static final String MATCH_PRICE = "9900";
	public static final String CHANGE_PRICE_LO = "10500";
	public static final String CHANGE_PRICE_HI = "11500";

	private final UserRepository userRepository;
	private final AccountRepository accountRepository;
	private final StockRepository stockRepository;
	private final DataSource dataSource;
	private final RedisTemplate<String, Object> redisTemplate;

	public LargeScaleSeed(
		UserRepository userRepository,
		AccountRepository accountRepository,
		StockRepository stockRepository,
		DataSource dataSource,
		RedisTemplate<String, Object> redisTemplate) {
		this.userRepository = userRepository;
		this.accountRepository = accountRepository;
		this.stockRepository = stockRepository;
		this.dataSource = dataSource;
		this.redisTemplate = redisTemplate;
	}

	public SeedResult seed(int stockCount, int orderCount) {
		long t0 = System.nanoTime();
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		User user = userRepository.save(User.builder()
			.email("ls-" + suffix + "@example.com")
			.password("pw")
			.nickname("ls-" + suffix)
			.walletAddress("wallet-ls-" + suffix)
			.userRole(UserRole.USER)
			.build());
		BigDecimal bal = BUY_MATCH.multiply(BigDecimal.valueOf(Math.max(orderCount, 1) + 1_000L));
		Account account = accountRepository.save(Account.builder()
			.accountName("ls-acct")
			.password("pw")
			.initialBalance(bal)
			.currentBalance(bal)
			.isActive(true)
			.user(user)
			.build());

		List<Stock> stocks = new ArrayList<>(stockCount);
		for (int i = 0; i < stockCount; i++) {
			stocks.add(stockRepository.save(Stock.builder()
				.stockName("LS " + suffix + "-" + i)
				.stockCode("L" + suffix + i)
				.stockStatus(StockStatus.ACTIVE)
				.build()));
		}

		int perStock = orderCount / stockCount;
		int remainder = orderCount % stockCount;
		Timestamp now = Timestamp.from(Instant.now());
		JdbcTemplate jdbc = new JdbcTemplate(dataSource);
		String sql = "INSERT INTO orders (type, quantity, price, total_price, order_status, account_id, stock_id, created_at, updated_at) "
			+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

		final int[] inserted = {0};
		for (int s = 0; s < stockCount; s++) {
			Stock stock = stocks.get(s);
			int n = perStock + (s < remainder ? 1 : 0);
			final Long stockId = stock.getId();
			final Long accountId = account.getId();
			jdbc.batchUpdate(sql, new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
				@Override
				public void setValues(PreparedStatement ps, int j) throws java.sql.SQLException {
					boolean matchableOrder = j == 0;
					Type type;
					BigDecimal price;
					if (matchableOrder) {
						type = Type.LIMIT_BUY;
						price = BUY_MATCH;
					} else if ((j % 2) == 0) {
						type = Type.LIMIT_BUY;
						price = BUY_UNMET;
					} else {
						type = Type.LIMIT_SELL;
						price = SELL_UNMET;
					}
					ps.setString(1, type.name());
					ps.setLong(2, 1L);
					ps.setBigDecimal(3, price);
					ps.setBigDecimal(4, price);
					ps.setString(5, OrderStatus.COMPLETED.name());
					ps.setLong(6, accountId);
					ps.setLong(7, stockId);
					ps.setTimestamp(8, now);
					ps.setTimestamp(9, now);
				}

				@Override
				public int getBatchSize() {
					return n;
				}
			});
			inserted[0] += n;
			seedRedisMapping(stock);
			redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), IDLE_PRICE);
		}

		// Hydrate Redis completeOrders from DB (setup — excluded from scenario windows).
		Map<Long, List<Long>> matchableByStock = new HashMap<>();
		Map<Long, Integer> pendingByStock = new HashMap<>();
		List<Map<String, Object>> rows = jdbc.queryForList(
			"SELECT id, type, quantity, price, total_price, order_status, account_id, stock_id FROM orders WHERE account_id = ?",
			account.getId());
		for (Map<String, Object> row : rows) {
			long orderId = ((Number)row.get("id")).longValue();
			long stockId = ((Number)row.get("stock_id")).longValue();
			long acctId = ((Number)row.get("account_id")).longValue();
			Type type = Type.valueOf(String.valueOf(row.get("type")));
			BigDecimal price = (BigDecimal)row.get("price");
			OrderStatus status = OrderStatus.valueOf(String.valueOf(row.get("order_status")));
			pendingByStock.merge(stockId, 1, Integer::sum);
			if (type == Type.LIMIT_BUY && BUY_MATCH.compareTo(price) == 0) {
				matchableByStock.computeIfAbsent(stockId, k -> new ArrayList<>()).add(orderId);
			}
			OrderCacheDto dto = OrderCacheDto.builder()
				.orderId(orderId)
				.accountId(acctId)
				.stockId(stockId)
				.quantity(((Number)row.get("quantity")).longValue())
				.price(price)
				.totalPrice((BigDecimal)row.get("total_price"))
				.type(type)
				.status(status)
				.build();
			redisTemplate.opsForList().rightPush("completeOrders:" + stockId, dto);
		}

		long seedMs = (System.nanoTime() - t0) / 1_000_000L;
		return new SeedResult(stocks, account, orderCount, stockCount, matchableByStock, pendingByStock,
			seedMs, inserted[0], rows.size());
	}

	public void seedRedisMapping(Stock stock) {
		redisTemplate.opsForValue().set("stockCode:" + stock.getStockCode(), stock.getId());
	}

	public void setAllPrices(List<Stock> stocks, String price) {
		for (Stock stock : stocks) {
			redisTemplate.opsForValue().set("stockPrice::" + stock.getStockCode(), price);
		}
	}

	public void clearAllPrices(List<Stock> stocks) {
		for (Stock stock : stocks) {
			redisTemplate.delete("stockPrice::" + stock.getStockCode());
		}
	}

	public record SeedResult(
		List<Stock> stocks,
		Account account,
		int orderCount,
		int stockCount,
		Map<Long, List<Long>> matchableByStock,
		Map<Long, Integer> pendingByStock,
		long seedMs,
		int inserted,
		int redisCached) {
		public int matchableTotal() {
			int n = 0;
			for (List<Long> ids : matchableByStock.values()) {
				n += ids.size();
			}
			return n;
		}
	}
}
