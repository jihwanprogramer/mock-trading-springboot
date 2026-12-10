package com.example.mockstalk.domain.trade.compare;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One measured repeat of a Scheduler vs Rabbit scenario. Numbers only — no estimates.
 */
public final class ComparisonMetrics {

	public final String scenario;
	public final String side; // SCHEDULER | RABBIT
	public final int repeatIndex;
	public final long wallMs;
	public final long sqlSelectCount;
	public final long fullScanSelectCount;
	public final long ordersExamined;
	public final long publishCount;
	public final long settleSuccess;
	public final long duplicateSettles;
	public final Long latencyAvgMs;
	public final Long latencyP95Ms;
	public final Long latencyMaxMs;
	public final Map<String, Object> extras;

	public ComparisonMetrics(
		String scenario,
		String side,
		int repeatIndex,
		long wallMs,
		long sqlSelectCount,
		long fullScanSelectCount,
		long ordersExamined,
		long publishCount,
		long settleSuccess,
		long duplicateSettles,
		Long latencyAvgMs,
		Long latencyP95Ms,
		Long latencyMaxMs,
		Map<String, Object> extras) {
		this.scenario = scenario;
		this.side = side;
		this.repeatIndex = repeatIndex;
		this.wallMs = wallMs;
		this.sqlSelectCount = sqlSelectCount;
		this.fullScanSelectCount = fullScanSelectCount;
		this.ordersExamined = ordersExamined;
		this.publishCount = publishCount;
		this.settleSuccess = settleSuccess;
		this.duplicateSettles = duplicateSettles;
		this.latencyAvgMs = latencyAvgMs;
		this.latencyP95Ms = latencyP95Ms;
		this.latencyMaxMs = latencyMaxMs;
		this.extras = extras == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(extras));
	}

	public String toJsonLine() {
		StringBuilder sb = new StringBuilder(256);
		sb.append('{');
		field(sb, "scenario", scenario, true);
		field(sb, "side", side, false);
		sb.append(",\"repeat\":").append(repeatIndex);
		sb.append(",\"wallMs\":").append(wallMs);
		sb.append(",\"sqlSelectCount\":").append(sqlSelectCount);
		sb.append(",\"fullScanSelectCount\":").append(fullScanSelectCount);
		sb.append(",\"ordersExamined\":").append(ordersExamined);
		sb.append(",\"publishCount\":").append(publishCount);
		sb.append(",\"settleSuccess\":").append(settleSuccess);
		sb.append(",\"duplicateSettles\":").append(duplicateSettles);
		if (latencyAvgMs != null) {
			sb.append(",\"latencyAvgMs\":").append(latencyAvgMs);
		}
		if (latencyP95Ms != null) {
			sb.append(",\"latencyP95Ms\":").append(latencyP95Ms);
		}
		if (latencyMaxMs != null) {
			sb.append(",\"latencyMaxMs\":").append(latencyMaxMs);
		}
		if (!extras.isEmpty()) {
			sb.append(",\"extras\":{");
			boolean first = true;
			for (Map.Entry<String, Object> e : extras.entrySet()) {
				if (!first) {
					sb.append(',');
				}
				first = false;
				sb.append('"').append(escape(e.getKey())).append('"').append(':');
				Object v = e.getValue();
				if (v instanceof Number || v instanceof Boolean) {
					sb.append(v);
				} else {
					sb.append('"').append(escape(String.valueOf(v))).append('"');
				}
			}
			sb.append('}');
		}
		sb.append('}');
		return sb.toString();
	}

	private static void field(StringBuilder sb, String key, String value, boolean first) {
		if (!first) {
			sb.append(',');
		}
		sb.append('"').append(key).append('"').append(':')
			.append('"').append(escape(value)).append('"');
	}

	private static String escape(String s) {
		return s.replace("\\", "\\\\").replace("\"", "\\\"");
	}

	public static long percentile(List<Long> sortedAsc, double p) {
		if (sortedAsc.isEmpty()) {
			return 0L;
		}
		int idx = (int)Math.ceil(p * sortedAsc.size()) - 1;
		if (idx < 0) {
			idx = 0;
		}
		if (idx >= sortedAsc.size()) {
			idx = sortedAsc.size() - 1;
		}
		return sortedAsc.get(idx);
	}

	public static List<Long> sortedCopy(List<Long> values) {
		List<Long> copy = new ArrayList<>(values);
		Collections.sort(copy);
		return copy;
	}
}
