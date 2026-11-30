package com.example.mockstalk.domain.trade.benchmark;

import java.math.BigDecimal;

/**
 * Test-only per-order settle message (one AMQP message = one orderId).
 * Not the production stock.price event shape.
 */
public record BenchSettleMessage(Long orderId, Long stockId, BigDecimal settlePrice) {
}
