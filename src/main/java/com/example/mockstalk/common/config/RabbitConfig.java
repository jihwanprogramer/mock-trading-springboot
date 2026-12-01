package com.example.mockstalk.common.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * stock.price topology. Publisher confirms are enabled via
 * {@code spring.rabbitmq.publisher-confirm-type=correlated} so
 * {@link com.example.mockstalk.domain.trade.service.StockPriceEventPublisher} can wait on
 * {@link org.springframework.amqp.rabbit.connection.CorrelationData}.
 */
@Configuration
public class RabbitConfig {

	public static final String EXCHANGE_NAME = "stock.exchange";
	public static final String QUEUE_NAME = "stock.price";
	public static final String ROUTING_KEY = "stock.price";

	@Bean
	public TopicExchange exchange() {
		return new TopicExchange(EXCHANGE_NAME);
	}

	@Bean
	public Queue queue() {
		return new Queue(QUEUE_NAME);
	}

	@Bean
	public Binding binding(Queue queue, TopicExchange exchange) {
		return BindingBuilder.bind(queue).to(exchange).with(ROUTING_KEY);
	}

	@Bean
	public MessageConverter messageConverter() {
		return new Jackson2JsonMessageConverter();
	}

	@Bean
	public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
		RabbitTemplate template = new RabbitTemplate(connectionFactory);
		template.setMessageConverter(messageConverter());
		// Unroutable messages return to the template; confirm wait still fails closed on timeout/NACK.
		template.setMandatory(true);
		return template;
	}
}
