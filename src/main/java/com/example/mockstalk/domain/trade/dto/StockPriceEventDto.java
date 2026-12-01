package com.example.mockstalk.domain.trade.dto;

import java.math.BigDecimal;
import java.time.Instant;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Payload for {@code stock.price}. Jackson2JsonMessageConverter needs no-args + setters.
 * Minimal extension: optional stockCode, eventId, occurredAt for dup/stale defense.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class StockPriceEventDto {
	private Long stockId;
	/** Optional ticker; useful for logging / bridge correlation. */
	private String stockCode;
	private BigDecimal currentPrice;
	/** Unique per publish; duplicate deliveries with same id are ignored by TradeService. */
	private String eventId;
	/** Event time; older-than-last-applied events are ignored by TradeService. */
	private Instant occurredAt;

	/** Backward-compatible ctor used by older call sites / tests. */
	public StockPriceEventDto(Long stockId, BigDecimal currentPrice) {
		this(stockId, null, currentPrice, null, null);
	}
}
