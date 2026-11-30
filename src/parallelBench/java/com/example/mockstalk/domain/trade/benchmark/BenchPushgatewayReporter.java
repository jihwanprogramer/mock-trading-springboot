package com.example.mockstalk.domain.trade.benchmark;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

import lombok.extern.slf4j.Slf4j;

/**
 * Test-only Pushgateway client (Prometheus text format). Best-effort: never fails the bench.
 */
@Slf4j
public final class BenchPushgatewayReporter {

	public static final String JOB = "mockstalk_parallel_settlement";

	private final String baseUrl;
	private final String runId;
	private final int accountCount;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

	public BenchPushgatewayReporter(String baseUrl) {
		this(baseUrl, "default", 1);
	}

	public BenchPushgatewayReporter(String baseUrl, String runId, int accountCount) {
		this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/$", "");
		this.runId = (runId == null || runId.isBlank()) ? "default" : runId.replaceAll("[^a-zA-Z0-9._-]", "_");
		this.accountCount = Math.max(1, accountCount);
	}

	public boolean isConfigured() {
		return baseUrl != null && !baseUrl.isBlank();
	}

	public void push(ParallelSettlementMetrics m, long queueDepth) {
		if (!isConfigured()) {
			return;
		}
		String labels = String.format(Locale.ROOT,
			"order_count=\"%d\",repeat=\"%d\",rabbit_consumers=\"%d\",run_id=\"%s\",accounts=\"%d\"",
			m.getTotalOrders(), m.getRepeatIndex(), m.getRabbitConsumers(), runId, accountCount);
		String body = ""
			+ metric("mockstalk_bench_settled", labels, m.getSettledDbCount())
			+ metric("mockstalk_bench_tps", labels, m.getTps())
			+ metric("mockstalk_bench_avg_latency_ms", labels, m.getAvgLatencyMillis())
			+ metric("mockstalk_bench_failures", labels, m.getFailures())
			+ metric("mockstalk_bench_lock_failures", labels, m.getLockAcquireFailures())
			+ metric("mockstalk_bench_duplicate_trade_orders", labels, m.getDuplicateTradeOrders())
			+ metric("mockstalk_bench_redis_leftover", labels, m.getRedisLeftover())
			+ metric("mockstalk_bench_queue_depth", labels, queueDepth)
			+ metric("mockstalk_bench_rabbit_consumers", labels, m.getRabbitConsumers())
			+ metric("mockstalk_bench_setup_ms", labels, m.getSetupMillis())
			+ metric("mockstalk_bench_settle_ms", labels, m.getSettleMillis())
			+ metric("mockstalk_bench_total_orders", labels, m.getTotalOrders())
			+ metric("mockstalk_bench_trades", labels, m.getTradeRowCount())
			+ metric("mockstalk_bench_accounts", labels, accountCount);
		doPut(m.getTotalOrders(), m.getRepeatIndex(), m.getRabbitConsumers(), body);
	}

	public void pushLive(int rabbitConsumers, int orderCount, int repeat, long settledCalls, long failures,
		long lockFails, double avgLatencyMs, long queueDepth, long setupMs) {
		if (!isConfigured()) {
			return;
		}
		String labels = String.format(Locale.ROOT,
			"order_count=\"%d\",repeat=\"%d\",rabbit_consumers=\"%d\",run_id=\"%s\",accounts=\"%d\"",
			orderCount, repeat, rabbitConsumers, runId, accountCount);
		String body = ""
			+ metric("mockstalk_bench_settled", labels, settledCalls)
			+ metric("mockstalk_bench_avg_latency_ms", labels, avgLatencyMs)
			+ metric("mockstalk_bench_failures", labels, failures)
			+ metric("mockstalk_bench_lock_failures", labels, lockFails)
			+ metric("mockstalk_bench_queue_depth", labels, queueDepth)
			+ metric("mockstalk_bench_rabbit_consumers", labels, rabbitConsumers)
			+ metric("mockstalk_bench_setup_ms", labels, setupMs)
			+ metric("mockstalk_bench_total_orders", labels, orderCount)
			+ metric("mockstalk_bench_accounts", labels, accountCount);
		doPut(orderCount, repeat, rabbitConsumers, body);
	}

	private void doPut(int orderCount, int repeat, int rabbitConsumers, String body) {
		String grouping = String.format(Locale.ROOT,
			"order_count/%d/repeat/%d/rabbit_consumers/%d/run_id/%s/accounts/%d",
			orderCount, repeat, rabbitConsumers, runId, accountCount);
		String url = baseUrl + "/metrics/job/" + JOB + "/" + grouping;
		try {
			HttpRequest req = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(5))
				.header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
				.PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
				.build();
			HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
			if (res.statusCode() >= 300) {
				log.warn("Pushgateway push HTTP {}: {}", res.statusCode(), res.body());
			}
		} catch (IOException | InterruptedException e) {
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			log.warn("Pushgateway push skipped: {}", e.toString());
		}
	}

	private static String metric(String name, String labels, double value) {
		return name + "{" + labels + "} " + String.format(Locale.ROOT, "%.6f", value) + "\n";
	}

	private static String metric(String name, String labels, long value) {
		return name + "{" + labels + "} " + value + "\n";
	}
}
