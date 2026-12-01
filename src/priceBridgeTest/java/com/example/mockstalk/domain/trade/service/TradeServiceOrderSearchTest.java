package com.example.mockstalk.domain.trade.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import com.example.mockstalk.domain.trade.repository.TradeRepository;

/**
 * Stage B (unsettled order search): DTO limit-filter before {@code findAllById},
 * entity re-validate fail-closed, no wrong settle.
 */
@ExtendWith(MockitoExtension.class)
class TradeServiceOrderSearchTest {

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

	@Nested
	@DisplayName("isPriceMatchCandidate")
	class CandidatePredicate {

		@Test
		void limitBuy_matchesWhenCurrentAtOrBelowLimit() {
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_BUY, new BigDecimal("10000"), new BigDecimal("9900"))).isTrue();
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_BUY, new BigDecimal("10000"), new BigDecimal("10000"))).isTrue();
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_BUY, new BigDecimal("10000"), new BigDecimal("10001"))).isFalse();
		}

		@Test
		void limitSell_matchesWhenCurrentAtOrAboveLimit() {
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_SELL, new BigDecimal("10000"), new BigDecimal("10100"))).isTrue();
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_SELL, new BigDecimal("10000"), new BigDecimal("10000"))).isTrue();
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_SELL, new BigDecimal("10000"), new BigDecimal("9999"))).isFalse();
		}

		@Test
		void marketAlwaysCandidate_nullLimitFailsClosed() {
			assertThat(TradeService.isPriceMatchCandidate(
				Type.MARKET_BUY, null, new BigDecimal("1"))).isTrue();
			assertThat(TradeService.isPriceMatchCandidate(
				Type.LIMIT_BUY, null, new BigDecimal("1"))).isFalse();
			assertThat(TradeService.isPriceMatchCandidate(
				null, new BigDecimal("1"), new BigDecimal("1"))).isFalse();
		}
	}

	@Test
	@DisplayName("unmet limits: no findAllById hydrate and no settle")
	void unmetLimits_skipHydrate() {
		Long stockId = 7L;
		OrderFixture highBuy = fixture(stockId, 1L, 10L, Type.LIMIT_BUY, "9000");
		OrderFixture lowSell = fixture(stockId, 2L, 11L, Type.LIMIT_SELL, "11000");
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(highBuy.dto, lowSell.dto));

		tradeService.onPriceUpdated(stockId, new BigDecimal("10000"));

		verify(orderRepository, never()).findAllById(anyList());
		verify(self, never()).settleUnderAccountLock(any(), any(), any(), any());
		verify(completeOrderRedisCache, never()).remove(any());
	}

	@Test
	@DisplayName("many pending / one match: findAllById only receives matching id")
	void manyPending_hydratesOnlyMatch() {
		Long stockId = 8L;
		OrderFixture match = fixture(stockId, 100L, 10L, Type.LIMIT_BUY, "10000");
		OrderFixture missA = fixture(stockId, 101L, 11L, Type.LIMIT_BUY, "9000");
		OrderFixture missB = fixture(stockId, 102L, 12L, Type.LIMIT_SELL, "12000");
		when(completeOrderRedisCache.getOrders(stockId))
			.thenReturn(List.of(missA.dto, match.dto, missB.dto));
		when(orderRepository.findAllById(List.of(100L))).thenReturn(List.of(match.order));
		when(orderRepository.findAccountIdByOrderId(100L)).thenReturn(Optional.of(10L));

		tradeService.onPriceUpdated(stockId, new BigDecimal("9900"));

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<Long>> ids = ArgumentCaptor.forClass(List.class);
		verify(orderRepository, times(1)).findAllById(ids.capture());
		assertThat(ids.getValue()).containsExactly(100L);
		verify(self, times(1)).settleUnderAccountLock(eq(10L), eq(100L), eq(match.stock), eq(new BigDecimal("9900")));
		verify(completeOrderRedisCache).remove(match.dto);
		verify(completeOrderRedisCache, never()).remove(missA.dto);
		verify(completeOrderRedisCache, never()).remove(missB.dto);
	}

	@Test
	@DisplayName("stale DTO more permissive than entity: no settle (fail closed)")
	void staleDtoPermissive_noWrongSettle() {
		Long stockId = 9L;
		// DTO claims limit 10000 (would match 9900); persisted order limit is 9800 (does not match).
		Account account = Account.builder().id(10L).currentBalance(new BigDecimal("1e6")).initialBalance(new BigDecimal("1e6")).build();
		Stock stock = Stock.builder().id(stockId).stockCode("X").stockName("x").build();
		Order entity = Order.builder()
			.id(200L)
			.account(account)
			.stock(stock)
			.quantity(1L)
			.price(new BigDecimal("9800"))
			.totalPrice(new BigDecimal("9800"))
			.type(Type.LIMIT_BUY)
			.orderStatus(OrderStatus.COMPLETED)
			.build();
		OrderCacheDto staleDto = OrderCacheDto.builder()
			.orderId(200L)
			.accountId(10L)
			.stockId(stockId)
			.quantity(1L)
			.price(new BigDecimal("10000"))
			.totalPrice(new BigDecimal("10000"))
			.type(Type.LIMIT_BUY)
			.status(OrderStatus.COMPLETED)
			.build();

		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(staleDto));
		when(orderRepository.findAllById(List.of(200L))).thenReturn(List.of(entity));

		tradeService.onPriceUpdated(stockId, new BigDecimal("9900"));

		verify(orderRepository).findAllById(List.of(200L));
		verify(self, never()).settleUnderAccountLock(any(), any(), any(), any());
		verify(completeOrderRedisCache, never()).remove(any());
	}

	@Test
	@DisplayName("cache SETTLE status: remove without findAllById")
	void settleTombstoneInCache_removedWithoutHydrate() {
		Long stockId = 10L;
		OrderCacheDto settled = OrderCacheDto.builder()
			.orderId(300L)
			.accountId(10L)
			.stockId(stockId)
			.quantity(1L)
			.price(new BigDecimal("10000"))
			.totalPrice(new BigDecimal("10000"))
			.type(Type.LIMIT_BUY)
			.status(OrderStatus.SETTLE)
			.build();
		when(completeOrderRedisCache.getOrders(stockId)).thenReturn(List.of(settled));

		tradeService.onPriceUpdated(stockId, new BigDecimal("9900"));

		verify(orderRepository, never()).findAllById(anyList());
		verify(completeOrderRedisCache).remove(settled);
		verify(self, never()).settleUnderAccountLock(any(), any(), any(), any());
	}

	private OrderFixture fixture(Long stockId, Long orderId, Long accountId, Type type, String limit) {
		Account account = Account.builder()
			.id(accountId)
			.currentBalance(new BigDecimal("1000000"))
			.initialBalance(new BigDecimal("1000000"))
			.build();
		Stock stock = Stock.builder().id(stockId).stockCode("C" + stockId).stockName("n").build();
		Order order = Order.builder()
			.id(orderId)
			.account(account)
			.stock(stock)
			.quantity(1L)
			.price(new BigDecimal(limit))
			.totalPrice(new BigDecimal(limit))
			.type(type)
			.orderStatus(OrderStatus.COMPLETED)
			.build();
		return new OrderFixture(stock, order, OrderCacheDto.from(order));
	}

	private record OrderFixture(Stock stock, Order order, OrderCacheDto dto) {
	}
}
