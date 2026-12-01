package com.example.mockstalk.domain.trade.listener;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;
import com.example.mockstalk.domain.trade.service.StockPriceEventPublisher;

import lombok.RequiredArgsConstructor;

/**
 * Manual / test ingress onto {@code stock.price}.
 * Does <strong>not</strong> write Redis {@code stockPrice::{code}} — WS bridge does.
 */
@RestController
@RequestMapping("/api/test/price")
@RequiredArgsConstructor
public class PricePublishController {

	private final StockPriceEventPublisher stockPriceEventPublisher;

	@PostMapping
	public ResponseEntity<String> publishPrice(@RequestParam Long stockId,
		@RequestParam BigDecimal currentPrice,
		@RequestParam(required = false) String stockCode) {
		StockPriceEventDto event = new StockPriceEventDto(
			stockId,
			stockCode,
			currentPrice,
			UUID.randomUUID().toString(),
			Instant.now());
		stockPriceEventPublisher.publish(event);
		return ResponseEntity.ok("테스트 메시지 발행 완료");
	}
}
