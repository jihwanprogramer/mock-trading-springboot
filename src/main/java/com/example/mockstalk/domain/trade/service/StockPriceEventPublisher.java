package com.example.mockstalk.domain.trade.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;

import lombok.extern.slf4j.Slf4j;

/**
 * Publishes to {@code stock.exchange} / routing key {@code stock.price} with publisher confirms.
 * <p>
 * P2: change-path callers use {@link #publishChangedPrice} (mint one {@code eventId}, bounded retry
 * ≤N with the <em>same</em> eventId, wait for confirm). Redis SET is the caller's responsibility
 * <em>after</em> ACK. No Outbox.
 */
@Slf4j
@Service
public class StockPriceEventPublisher {

	public static final int DEFAULT_MAX_ATTEMPTS = 3;
	/** Per-attempt confirm wait ceiling (ACK returns early). Stage A tuned from 2000→500. */
	public static final long DEFAULT_CONFIRM_TIMEOUT_MS = 500L;
	public static final long DEFAULT_RETRY_BACKOFF_MS = 20L;

	private final RabbitTemplate rabbitTemplate;
	private final int maxAttempts;
	private final long confirmTimeoutMs;
	private final long retryBackoffMs;

	/** Spring must use this ctor (RabbitTemplate + @Value publish knobs). */
	@Autowired
	public StockPriceEventPublisher(
		RabbitTemplate rabbitTemplate,
		@Value("${mockstalk.rabbit.publish.max-attempts:3}") int maxAttempts,
		@Value("${mockstalk.rabbit.publish.confirm-timeout-ms:500}") long confirmTimeoutMs,
		@Value("${mockstalk.rabbit.publish.retry-backoff-ms:20}") long retryBackoffMs) {
		this.rabbitTemplate = rabbitTemplate;
		this.maxAttempts = Math.max(1, maxAttempts);
		this.confirmTimeoutMs = Math.max(1L, confirmTimeoutMs);
		this.retryBackoffMs = Math.max(0L, retryBackoffMs);
	}

	/** Test / default-property constructor (3 attempts, 500ms confirm ceiling, 20ms backoff). */
	public StockPriceEventPublisher(RabbitTemplate rabbitTemplate) {
		this(rabbitTemplate, DEFAULT_MAX_ATTEMPTS, DEFAULT_CONFIRM_TIMEOUT_MS, DEFAULT_RETRY_BACKOFF_MS);
	}

	/**
	 * Mint one eventId for this price tick; retry the same payload up to {@code maxAttempts}.
	 * New price ticks must call this again (new eventId).
	 *
	 * @return the published event on ACK; empty when all attempts fail (NACK / timeout / send fail)
	 */
	public Optional<StockPriceEventDto> publishChangedPrice(Long stockId, String stockCode,
		BigDecimal currentPrice) {
		StockPriceEventDto event = new StockPriceEventDto(
			stockId,
			stockCode,
			currentPrice,
			UUID.randomUUID().toString(),
			Instant.now());
		for (int attempt = 1; attempt <= maxAttempts; attempt++) {
			PublishConfirmResult result = publishOnceWithConfirm(event);
			if (result == PublishConfirmResult.ACK) {
				if (attempt > 1) {
					log.info("시세 이벤트 발행 재시도 성공. stockId={}, eventId={}, attempt={}/{}",
						stockId, event.getEventId(), attempt, maxAttempts);
				}
				return Optional.of(event);
			}
			log.warn("시세 이벤트 발행 실패. stockId={}, stockCode={}, eventId={}, result={}, attempt={}/{}",
				stockId, stockCode, event.getEventId(), result, attempt, maxAttempts);
			if (attempt < maxAttempts) {
				sleepBackoff();
			}
		}
		log.error("시세 이벤트 발행 재시도 소진. stockId={}, stockCode={}, eventId={}, attempts={}",
			stockId, stockCode, event.getEventId(), maxAttempts);
		return Optional.empty();
	}

	/**
	 * Single publish + confirm wait. Distinguishes ACK / NACK / TIMEOUT / SEND_FAILED.
	 * Same {@code eventId} is reused by {@link #publishChangedPrice} across retries.
	 */
	public PublishConfirmResult publishOnceWithConfirm(StockPriceEventDto event) {
		CorrelationData correlation = new CorrelationData(event.getEventId());
		try {
			rabbitTemplate.convertAndSend(
				RabbitConfig.EXCHANGE_NAME,
				RabbitConfig.ROUTING_KEY,
				event,
				correlation);
		} catch (RuntimeException e) {
			log.error("시세 이벤트 전송 실패. stockId={}, stockCode={}, eventId={}",
				event.getStockId(), event.getStockCode(), event.getEventId(), e);
			return PublishConfirmResult.SEND_FAILED;
		}
		return awaitConfirm(correlation, event);
	}

	/**
	 * One-shot publish with confirm; throws when not ACK.
	 * Used by manual test ingress ({@code PricePublishController}).
	 */
	public void publish(StockPriceEventDto event) {
		PublishConfirmResult result = publishOnceWithConfirm(event);
		if (result != PublishConfirmResult.ACK) {
			throw new IllegalStateException("시세 이벤트 publisher confirm 실패: " + result
				+ " eventId=" + event.getEventId());
		}
	}

	/**
	 * Convenience: mint + bounded retry. Throws when retries exhaust.
	 * Prefer {@link #publishChangedPrice} when the caller must SET Redis only after success.
	 */
	public void publish(Long stockId, String stockCode, BigDecimal currentPrice) {
		publishChangedPrice(stockId, stockCode, currentPrice)
			.orElseThrow(() -> new IllegalStateException(
				"시세 이벤트 발행 재시도 소진. stockId=" + stockId + ", stockCode=" + stockCode));
	}

	int getMaxAttempts() {
		return maxAttempts;
	}

	long getConfirmTimeoutMs() {
		return confirmTimeoutMs;
	}

	private PublishConfirmResult awaitConfirm(CorrelationData correlation, StockPriceEventDto event) {
		try {
			CorrelationData.Confirm confirm = correlation.getFuture()
				.get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
			if (confirm == null) {
				log.warn("publisher confirm null. eventId={}", event.getEventId());
				return PublishConfirmResult.TIMEOUT;
			}
			if (confirm.isAck()) {
				return PublishConfirmResult.ACK;
			}
			log.warn("publisher NACK. eventId={}, reason={}", event.getEventId(), confirm.getReason());
			return PublishConfirmResult.NACK;
		} catch (TimeoutException e) {
			log.warn("publisher confirm timeout ({}ms). eventId={}", confirmTimeoutMs, event.getEventId());
			return PublishConfirmResult.TIMEOUT;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			log.warn("publisher confirm wait interrupted. eventId={}", event.getEventId());
			return PublishConfirmResult.TIMEOUT;
		} catch (Exception e) {
			log.error("publisher confirm wait failed. eventId={}", event.getEventId(), e);
			return PublishConfirmResult.SEND_FAILED;
		}
	}

	private void sleepBackoff() {
		if (retryBackoffMs <= 0L) {
			return;
		}
		try {
			Thread.sleep(retryBackoffMs);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
