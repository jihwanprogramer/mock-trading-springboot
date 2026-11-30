package com.example.mockstalk.domain.trade.benchmark;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

/**
 * Test-only config entry for the Rabbit parallel settlement benchmark.
 * Imports test-only bench.settle topology — production RabbitConfig untouched.
 */
@TestConfiguration
@Import(ParallelSettlementRabbitConfig.class)
public class ParallelSettlementTestConfig {
}
