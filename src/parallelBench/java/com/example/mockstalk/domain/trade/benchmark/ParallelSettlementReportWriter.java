package com.example.mockstalk.domain.trade.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Append-only / timestamped reports — never overwrites an existing measurement file.
 * Labels use <strong>Rabbit Consumer</strong> counts (not BlockingQueue workers).
 */
public final class ParallelSettlementReportWriter {

	private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
		.withZone(ZoneId.of("UTC"));

	private ParallelSettlementReportWriter() {
	}

	public static Path write(List<ParallelSettlementMetrics> results, Path reportDir) throws IOException {
		return write(results, reportDir, null, 1);
	}

	public static Path write(List<ParallelSettlementMetrics> results, Path reportDir, String runId, int accountCount)
		throws IOException {
		Files.createDirectories(reportDir);
		String stamp = FILE_TS.format(Instant.now());
		String safeRun = (runId == null || runId.isBlank()) ? "norun" : runId.replaceAll("[^a-zA-Z0-9._-]", "_");
		Path md = unique(reportDir.resolve("rabbit-settlement-" + safeRun + "-" + stamp + ".md"));
		Path json = unique(reportDir.resolve("rabbit-settlement-" + safeRun + "-" + stamp + ".json"));

		StringBuilder mdBody = new StringBuilder();
		mdBody.append("# RabbitMQ parallel settlement benchmark\n\n");
		mdBody.append("- model: test-only per-order message fan-out (NOT prod stock.price sequential settle)\n");
		mdBody.append("- generatedAtUtc: ").append(Instant.now()).append('\n');
		mdBody.append("- runId: ").append(safeRun).append('\n');
		mdBody.append("- accountCount: ").append(accountCount).append('\n');
		mdBody.append("- lockNote: account-scoped Redisson lock (SpEL #accountId from persisted order)\n");
		mdBody.append("- note: numbers below are measured in this run only — do not invent\n\n");
		mdBody.append("| rabbitConsumers | repeat | accounts | orders | settled | trades | dup | redisLeft | queueLeft | setupMs | settleMs | TPS | avgLatencyMs | failures | lockFail |\n");
		mdBody.append("|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");

		StringBuilder jsonBody = new StringBuilder();
		jsonBody.append("{\n  \"generatedAtUtc\": \"").append(Instant.now()).append("\",\n");
		jsonBody.append("  \"runId\": \"").append(safeRun).append("\",\n");
		jsonBody.append("  \"accountCount\": ").append(accountCount).append(",\n");
		jsonBody.append("  \"model\": \"test-only-per-order-rabbit-fanout\",\n");
		jsonBody.append("  \"lockScope\": \"account\",\n");
		jsonBody.append("  \"runs\": [\n");

		for (int i = 0; i < results.size(); i++) {
			ParallelSettlementMetrics m = results.get(i);
			mdBody.append(String.format(Locale.ROOT,
				"| %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %.2f | %.2f | %d | %d |\n",
				m.getRabbitConsumers(), m.getRepeatIndex(), accountCount, m.getTotalOrders(), m.getSettledDbCount(),
				m.getTradeRowCount(), m.getDuplicateTradeOrders(), m.getRedisLeftover(), m.getQueueLeftover(),
				m.getSetupMillis(), m.getSettleMillis(), m.getTps(), m.getAvgLatencyMillis(),
				m.getFailures(), m.getLockAcquireFailures()));

			jsonBody.append("    {");
			jsonBody.append("\"rabbitConsumers\":").append(m.getRabbitConsumers()).append(',');
			jsonBody.append("\"repeat\":").append(m.getRepeatIndex()).append(',');
			jsonBody.append("\"accountCount\":").append(accountCount).append(',');
			jsonBody.append("\"totalOrders\":").append(m.getTotalOrders()).append(',');
			jsonBody.append("\"settled\":").append(m.getSettledDbCount()).append(',');
			jsonBody.append("\"trades\":").append(m.getTradeRowCount()).append(',');
			jsonBody.append("\"duplicateTradeOrders\":").append(m.getDuplicateTradeOrders()).append(',');
			jsonBody.append("\"redisLeftover\":").append(m.getRedisLeftover()).append(',');
			jsonBody.append("\"queueLeftover\":").append(m.getQueueLeftover()).append(',');
			jsonBody.append("\"setupMillis\":").append(m.getSetupMillis()).append(',');
			jsonBody.append("\"settleMillis\":").append(m.getSettleMillis()).append(',');
			jsonBody.append("\"tps\":").append(String.format(Locale.ROOT, "%.4f", m.getTps())).append(',');
			jsonBody.append("\"avgLatencyMillis\":")
				.append(String.format(Locale.ROOT, "%.4f", m.getAvgLatencyMillis())).append(',');
			jsonBody.append("\"failures\":").append(m.getFailures()).append(',');
			jsonBody.append("\"lockAcquireFailures\":").append(m.getLockAcquireFailures());
			jsonBody.append('}');
			if (i + 1 < results.size()) {
				jsonBody.append(',');
			}
			jsonBody.append('\n');
		}
		jsonBody.append("  ]\n}\n");

		Files.writeString(md, mdBody.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
		Files.writeString(json, jsonBody.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
		return md;
	}

	private static Path unique(Path path) {
		if (!Files.exists(path)) {
			return path;
		}
		String name = path.getFileName().toString();
		int dot = name.lastIndexOf('.');
		String base = dot >= 0 ? name.substring(0, dot) : name;
		String ext = dot >= 0 ? name.substring(dot) : "";
		int n = 1;
		Path candidate;
		do {
			candidate = path.getParent().resolve(base + "-" + n + ext);
			n++;
		} while (Files.exists(candidate));
		return candidate;
	}
}
