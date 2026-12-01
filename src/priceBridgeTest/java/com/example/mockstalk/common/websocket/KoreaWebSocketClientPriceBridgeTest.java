package com.example.mockstalk.common.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.example.mockstalk.domain.stock.repository.StockRepository;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.service.StockPriceEventPublisher;

@Tag("mock")
@ExtendWith(MockitoExtension.class)
class KoreaWebSocketClientPriceBridgeTest {

	@Mock
	private RedisTemplate<String, Object> redisTemplate;
	@Mock
	private StockRepository stockRepository;
	@Mock
	private StockPriceEventPublisher stockPriceEventPublisher;
	@Mock
	private ValueOperations<String, Object> valueOperations;

	private KoreaWebSocketClient client;

	@BeforeEach
	void setUp() {
		when(redisTemplate.opsForValue()).thenReturn(valueOperations);
		client = new KoreaWebSocketClient(redisTemplate, stockRepository, stockPriceEventPublisher);
	}

	@Test
	@DisplayName("[mock] first tick: publish then SET (not SET-then-publish)")
	void firstTick_publishThenSet() {
		when(valueOperations.get("stockPrice::005930")).thenReturn(null);
		when(valueOperations.get("stockCode:005930")).thenReturn(1L);
		when(stockPriceEventPublisher.publishChangedPrice(eq(1L), eq("005930"), eq(new BigDecimal("10000"))))
			.thenReturn(Optional.of(event(1L, "005930", "10000", "evt-1")));

		boolean published = client.processPriceTick("005930", "10000");

		assertThat(published).isTrue();
		var inOrder = org.mockito.Mockito.inOrder(stockPriceEventPublisher, valueOperations);
		inOrder.verify(stockPriceEventPublisher).publishChangedPrice(eq(1L), eq("005930"), eq(new BigDecimal("10000")));
		inOrder.verify(valueOperations).set(eq("stockPrice::005930"), eq("10000"), eq(Duration.ofMinutes(5)));
	}

	@Test
	@DisplayName("[mock] same price: TTL SET only, zero publish attempts")
	void samePrice_noPublish() {
		when(valueOperations.get("stockPrice::005930")).thenReturn("10000");

		boolean published = client.processPriceTick("005930", "10000");

		assertThat(published).isFalse();
		verify(valueOperations).set(eq("stockPrice::005930"), eq("10000"), eq(Duration.ofMinutes(5)));
		verify(stockPriceEventPublisher, never()).publishChangedPrice(any(), any(), any());
	}

	@Test
	@DisplayName("[mock] price change: publish once then SET")
	void priceChange_publishesOnce() {
		when(valueOperations.get("stockPrice::005930")).thenReturn("10000");
		when(valueOperations.get("stockCode:005930")).thenReturn(1L);
		when(stockPriceEventPublisher.publishChangedPrice(eq(1L), eq("005930"), eq(new BigDecimal("10100"))))
			.thenReturn(Optional.of(event(1L, "005930", "10100", "evt-2")));

		boolean published = client.processPriceTick("005930", "10100");

		assertThat(published).isTrue();
		verify(stockPriceEventPublisher, times(1))
			.publishChangedPrice(eq(1L), eq("005930"), eq(new BigDecimal("10100")));
		verify(valueOperations).set(eq("stockPrice::005930"), eq("10100"), eq(Duration.ofMinutes(5)));
	}

	@Test
	@DisplayName("[mock] multi-symbol: independent change gates")
	void multiSymbol_independentGates() {
		when(valueOperations.get("stockPrice::005930")).thenReturn("10000");
		when(valueOperations.get("stockPrice::000660")).thenReturn(null);
		when(valueOperations.get("stockCode:000660")).thenReturn(2L);
		when(stockPriceEventPublisher.publishChangedPrice(eq(2L), eq("000660"), eq(new BigDecimal("200000"))))
			.thenReturn(Optional.of(event(2L, "000660", "200000", "evt-3")));

		assertThat(client.processPriceTick("005930", "10000")).isFalse();
		assertThat(client.processPriceTick("000660", "200000")).isTrue();

		verify(stockPriceEventPublisher, times(1))
			.publishChangedPrice(eq(2L), eq("000660"), eq(new BigDecimal("200000")));
		verify(stockPriceEventPublisher, never()).publishChangedPrice(eq(1L), any(), any());
	}

	@Test
	@DisplayName("[mock] missing stockCode→id: no SET advance, no publish (fail closed)")
	void missingStockIdMapping_noSetNoPublish() {
		when(valueOperations.get("stockPrice::005930")).thenReturn(null);
		when(valueOperations.get("stockCode:005930")).thenReturn(null);

		assertThat(client.processPriceTick("005930", "10000")).isFalse();
		verify(valueOperations, never()).set(eq("stockPrice::005930"), any(), any(Duration.class));
		verify(stockPriceEventPublisher, never()).publishChangedPrice(any(), any(), any());
	}

	@Test
	@DisplayName("[mock] publish exhaust → Redis unchanged")
	void publishExhaust_redisUnchanged() {
		when(valueOperations.get("stockPrice::005930")).thenReturn("10000");
		when(valueOperations.get("stockCode:005930")).thenReturn(1L);
		when(stockPriceEventPublisher.publishChangedPrice(eq(1L), eq("005930"), eq(new BigDecimal("10100"))))
			.thenReturn(Optional.empty());

		assertThat(client.processPriceTick("005930", "10100")).isFalse();
		verify(valueOperations, never()).set(eq("stockPrice::005930"), eq("10100"), any(Duration.class));
	}

	private static StockPriceEventDto event(long stockId, String code, String price, String eventId) {
		return new StockPriceEventDto(stockId, code, new BigDecimal(price), eventId, Instant.parse("2026-12-01T03:10:00Z"));
	}
}
