package com.example.mockstalk.domain.trade.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;

/**
 * Mock RabbitTemplate publisher-confirm tests (not a live broker).
 */
@Tag("mock")
@ExtendWith(MockitoExtension.class)
class StockPriceEventPublisherTest {

	@Mock
	private RabbitTemplate rabbitTemplate;

	@Test
	@DisplayName("[mock] Stage A defaults: maxAttempts=3, confirmTimeoutMs=500")
	void stageA_defaultConfirmTimeoutIs500() {
		StockPriceEventPublisher publisher = new StockPriceEventPublisher(rabbitTemplate);
		assertThat(publisher.getMaxAttempts()).isEqualTo(3);
		assertThat(publisher.getConfirmTimeoutMs()).isEqualTo(500L);
		assertThat(StockPriceEventPublisher.DEFAULT_CONFIRM_TIMEOUT_MS).isEqualTo(500L);
	}

	@Test
	@DisplayName("[mock] ACK: fills eventId + occurredAt and uses stock.exchange / stock.price")
	void publish_ack_sendsToStockPriceRoute() {
		ackOnSend();
		StockPriceEventPublisher publisher = newPublisher(3, 200, 0);

		Optional<StockPriceEventDto> result = publisher.publishChangedPrice(1L, "005930", new BigDecimal("10000"));

		assertThat(result).isPresent();
		ArgumentCaptor<StockPriceEventDto> captor = ArgumentCaptor.forClass(StockPriceEventDto.class);
		verify(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			captor.capture(),
			any(CorrelationData.class));
		StockPriceEventDto event = captor.getValue();
		assertThat(event.getStockId()).isEqualTo(1L);
		assertThat(event.getStockCode()).isEqualTo("005930");
		assertThat(event.getCurrentPrice()).isEqualByComparingTo("10000");
		assertThat(event.getEventId()).isNotBlank();
		assertThat(event.getOccurredAt()).isNotNull();
		assertThat(result.get().getEventId()).isEqualTo(event.getEventId());
	}

	@Test
	@DisplayName("[mock] NACK → PublishConfirmResult.NACK; retries exhaust → empty")
	void publish_nack_exhaustsRetries() {
		nackOnSend();
		StockPriceEventPublisher publisher = newPublisher(3, 200, 0);

		Optional<StockPriceEventDto> result = publisher.publishChangedPrice(1L, "005930", new BigDecimal("10000"));

		assertThat(result).isEmpty();
		verify(rabbitTemplate, times(3)).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));
	}

	@Test
	@DisplayName("[mock] confirm timeout → TIMEOUT; no ACK")
	void publish_confirmTimeout() {
		// never complete CorrelationData future
		doAnswer(inv -> null).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));
		StockPriceEventPublisher publisher = newPublisher(1, 50, 0);

		PublishConfirmResult once = publisher.publishOnceWithConfirm(new StockPriceEventDto(
			1L, "005930", new BigDecimal("10000"), "evt-to", java.time.Instant.parse("2026-12-01T03:00:00Z")));
		assertThat(once).isEqualTo(PublishConfirmResult.TIMEOUT);

		assertThat(publisher.publishChangedPrice(1L, "005930", new BigDecimal("10000"))).isEmpty();
	}

	@Test
	@DisplayName("[mock] fail, fail, ACK — same eventId across retries; ≤3 attempts")
	void publish_retryThenSuccess_sameEventId() {
		AtomicInteger attempts = new AtomicInteger();
		List<String> eventIds = new ArrayList<>();
		doAnswer(inv -> {
			StockPriceEventDto event = inv.getArgument(2);
			CorrelationData cd = inv.getArgument(3);
			eventIds.add(event.getEventId());
			int n = attempts.incrementAndGet();
			if (n < 3) {
				cd.getFuture().complete(new CorrelationData.Confirm(false, "transient-nack"));
			} else {
				cd.getFuture().complete(new CorrelationData.Confirm(true, null));
			}
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));

		StockPriceEventPublisher publisher = newPublisher(3, 200, 0);
		Optional<StockPriceEventDto> result = publisher.publishChangedPrice(1L, "005930", new BigDecimal("10000"));

		assertThat(result).isPresent();
		assertThat(attempts.get()).isEqualTo(3);
		assertThat(eventIds).hasSize(3);
		assertThat(eventIds).containsOnly(result.get().getEventId());
	}

	@Test
	@DisplayName("[mock] all retries fail → empty; SEND_FAILED mapped")
	void publish_allRetriesFail_sendFailed() {
		doThrow(new RuntimeException("broker down"))
			.when(rabbitTemplate).convertAndSend(
				eq(RabbitConfig.EXCHANGE_NAME),
				eq(RabbitConfig.ROUTING_KEY),
				any(StockPriceEventDto.class),
				any(CorrelationData.class));
		StockPriceEventPublisher publisher = newPublisher(3, 200, 0);

		assertThat(publisher.publishChangedPrice(1L, "005930", new BigDecimal("10000"))).isEmpty();
		verify(rabbitTemplate, times(3)).convertAndSend(
			any(String.class), any(String.class), any(StockPriceEventDto.class), any(CorrelationData.class));

		PublishConfirmResult once = newPublisher(1, 200, 0).publishOnceWithConfirm(
			new StockPriceEventDto(1L, "005930", new BigDecimal("1"), "e", java.time.Instant.now()));
		assertThat(once).isEqualTo(PublishConfirmResult.SEND_FAILED);
	}

	@Test
	@DisplayName("[mock] new price tick mints new eventId")
	void publish_newTick_newEventId() {
		ackOnSend();
		StockPriceEventPublisher publisher = newPublisher(3, 200, 0);

		String first = publisher.publishChangedPrice(1L, "005930", new BigDecimal("10000")).orElseThrow().getEventId();
		String second = publisher.publishChangedPrice(1L, "005930", new BigDecimal("10100")).orElseThrow().getEventId();
		assertThat(second).isNotEqualTo(first);
	}

	@Test
	@DisplayName("[mock] publish(event) throws when confirm is not ACK")
	void publish_event_throwsOnNack() {
		nackOnSend();
		StockPriceEventPublisher publisher = newPublisher(1, 200, 0);
		assertThatThrownBy(() -> publisher.publish(new StockPriceEventDto(
			1L, "005930", new BigDecimal("10000"), "evt", java.time.Instant.now())))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("NACK");
	}

	private StockPriceEventPublisher newPublisher(int maxAttempts, long timeoutMs, long backoffMs) {
		return new StockPriceEventPublisher(rabbitTemplate, maxAttempts, timeoutMs, backoffMs);
	}

	private void ackOnSend() {
		doAnswer(inv -> {
			CorrelationData cd = inv.getArgument(3);
			cd.getFuture().complete(new CorrelationData.Confirm(true, null));
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));
	}

	private void nackOnSend() {
		doAnswer(inv -> {
			CorrelationData cd = inv.getArgument(3);
			cd.getFuture().complete(new CorrelationData.Confirm(false, "forced-nack"));
			return null;
		}).when(rabbitTemplate).convertAndSend(
			eq(RabbitConfig.EXCHANGE_NAME),
			eq(RabbitConfig.ROUTING_KEY),
			any(StockPriceEventDto.class),
			any(CorrelationData.class));
	}
}
