package com.example.mockstalk.domain.trade.benchmark;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Test-only AMQP topology for per-order settle fan-out.
 * Does <strong>not</strong> modify production {@code RabbitConfig} / {@code stock.price}.
 */
@TestConfiguration
public class ParallelSettlementRabbitConfig {

	public static final String EXCHANGE = "bench.settle.exchange";
	public static final String QUEUE = "bench.settle";
	public static final String ROUTING_KEY = "bench.settle";

	@Bean
	DirectExchange benchSettleExchange() {
		return new DirectExchange(EXCHANGE, true, false);
	}

	@Bean
	Queue benchSettleQueue() {
		return new Queue(QUEUE, true, false, false);
	}

	@Bean
	Binding benchSettleBinding(Queue benchSettleQueue, DirectExchange benchSettleExchange) {
		return BindingBuilder.bind(benchSettleQueue).to(benchSettleExchange).with(ROUTING_KEY);
	}
}
