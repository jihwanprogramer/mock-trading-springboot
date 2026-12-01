package com.example.mockstalk.domain.trade.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory.ConfirmType;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.example.mockstalk.common.config.RabbitConfig;
import com.example.mockstalk.domain.trade.dto.StockPriceEventDto;

/**
 * REAL broker publisher-confirm IT (Testcontainers RabbitMQ).
 * NACK / confirm-timeout paths are covered by mock {@link StockPriceEventPublisherTest}.
 */
@Tag("real-broker")
@Testcontainers(disabledWithoutDocker = true)
class StockPricePublishConfirmIT {

	@Container
	static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:3-management"));

	private CachingConnectionFactory connectionFactory;
	private RabbitTemplate rabbitTemplate;
	private RabbitAdmin admin;
	private StockPriceEventPublisher publisher;

	@BeforeEach
	void setUp() {
		connectionFactory = new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getAmqpPort());
		connectionFactory.setUsername(RABBIT.getAdminUsername());
		connectionFactory.setPassword(RABBIT.getAdminPassword());
		connectionFactory.setPublisherConfirmType(ConfirmType.CORRELATED);
		connectionFactory.setPublisherReturns(true);

		rabbitTemplate = new RabbitTemplate(connectionFactory);
		rabbitTemplate.setMessageConverter(new Jackson2JsonMessageConverter());
		rabbitTemplate.setMandatory(true);

		admin = new RabbitAdmin(rabbitTemplate);
		TopicExchange exchange = new TopicExchange(RabbitConfig.EXCHANGE_NAME);
		// Non-auto-delete: receiveAndConvert must not drop the queue between Stage A repeats.
		Queue queue = new Queue(RabbitConfig.QUEUE_NAME, false, false, false);
		admin.declareExchange(exchange);
		admin.declareQueue(queue);
		admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with(RabbitConfig.ROUTING_KEY));
		admin.purgeQueue(RabbitConfig.QUEUE_NAME, false);

		// Stage A production ceiling (500ms); ACK returns early on healthy broker.
		publisher = new StockPriceEventPublisher(rabbitTemplate, 3, 500, 10);
	}

	@AfterEach
	void tearDown() {
		if (connectionFactory != null) {
			connectionFactory.destroy();
		}
	}

	@Test
	@DisplayName("[real-broker] success publish → confirm ACK + message on queue")
	void realBroker_publishAck() {
		Optional<StockPriceEventDto> published = publisher.publishChangedPrice(
			1L, "005930", new BigDecimal("10000"));

		assertThat(published).isPresent();
		assertThat(published.get().getEventId()).isNotBlank();

		Object received = rabbitTemplate.receiveAndConvert(RabbitConfig.QUEUE_NAME, 5_000);
		assertThat(received).isInstanceOf(StockPriceEventDto.class);
		StockPriceEventDto dto = (StockPriceEventDto)received;
		assertThat(dto.getEventId()).isEqualTo(published.get().getEventId());
		assertThat(dto.getCurrentPrice()).isEqualByComparingTo("10000");
	}

	@Test
	@DisplayName("[real-broker] Stage A: ACK latency under 500ms ceiling; no loss across repeats")
	void realBroker_ackLatencyUnderCeiling_noLoss() {
		int n = 10;
		long maxAckMs = 0L;
		long sumAckMs = 0L;
		for (int i = 0; i < n; i++) {
			long startNs = System.nanoTime();
			Optional<StockPriceEventDto> published = publisher.publishChangedPrice(
				3L, "005930", new BigDecimal(Integer.toString(10_000 + i)));
			long ackMs = (System.nanoTime() - startNs) / 1_000_000L;
			assertThat(published).as("publish %d", i).isPresent();
			assertThat(ackMs).as("ACK wall ms for publish %d", i).isLessThan(500L);
			maxAckMs = Math.max(maxAckMs, ackMs);
			sumAckMs += ackMs;

			Object received = rabbitTemplate.receiveAndConvert(RabbitConfig.QUEUE_NAME, 5_000);
			assertThat(received).isInstanceOf(StockPriceEventDto.class);
			assertThat(((StockPriceEventDto)received).getEventId())
				.isEqualTo(published.get().getEventId());
		}
		System.out.printf(
			"StageA confirm timing: n=%d avgAckMs=%.2f maxAckMs=%d ceilingMs=500 (no loss)%n",
			n, sumAckMs / (double)n, maxAckMs);
	}

	@Test
	@DisplayName("[real-broker] publishOnceWithConfirm returns ACK")
	void realBroker_onceWithConfirmAck() {
		StockPriceEventDto event = new StockPriceEventDto(
			9L, "035420", new BigDecimal("150000"), "evt-live-ack", java.time.Instant.parse("2026-12-01T03:30:00Z"));
		assertThat(publisher.publishOnceWithConfirm(event)).isEqualTo(PublishConfirmResult.ACK);
		Object received = rabbitTemplate.receiveAndConvert(RabbitConfig.QUEUE_NAME, 5_000);
		assertThat(received).isInstanceOf(StockPriceEventDto.class);
		assertThat(((StockPriceEventDto)received).getEventId()).isEqualTo("evt-live-ack");
	}

	@Test
	@DisplayName("[real-broker] new price tick → new eventId")
	void realBroker_newTick_newEventId() {
		Optional<StockPriceEventDto> first = publisher.publishChangedPrice(
			2L, "000660", new BigDecimal("200000"));
		Optional<StockPriceEventDto> second = publisher.publishChangedPrice(
			2L, "000660", new BigDecimal("200100"));

		assertThat(first).isPresent();
		assertThat(second).isPresent();
		assertThat(second.get().getEventId()).isNotEqualTo(first.get().getEventId());
	}
}
