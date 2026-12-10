package com.example.mockstalk.domain.trade.compare;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test-only JVM runtime snapshot (CPU / heap / GC). Best-effort — values are measured, not estimated.
 */
public final class RuntimeSampler {

	private final OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
	private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
	private final List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();

	private long gcCount0;
	private long gcTime0;

	public void markStart() {
		gcCount0 = gcCount();
		gcTime0 = gcTimeMs();
	}

	public Map<String, Object> snapshotDelta() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("heapUsedMb", memory.getHeapMemoryUsage().getUsed() / (1024 * 1024));
		m.put("heapMaxMb", memory.getHeapMemoryUsage().getMax() / (1024 * 1024));
		m.put("heapUsedPct", heapUsedPct());
		m.put("processCpuLoad", processCpuLoad());
		m.put("systemCpuLoad", systemCpuLoad());
		m.put("gcCountDelta", gcCount() - gcCount0);
		m.put("gcTimeMsDelta", gcTimeMs() - gcTime0);
		return m;
	}

	public double heapUsedPct() {
		long max = memory.getHeapMemoryUsage().getMax();
		if (max <= 0) {
			return -1;
		}
		return (100.0 * memory.getHeapMemoryUsage().getUsed()) / max;
	}

	private double processCpuLoad() {
		if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
			return sun.getProcessCpuLoad();
		}
		return -1;
	}

	private double systemCpuLoad() {
		if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
			return sun.getCpuLoad();
		}
		return -1;
	}

	private long gcCount() {
		long n = 0;
		for (GarbageCollectorMXBean gc : gcs) {
			long c = gc.getCollectionCount();
			if (c > 0) {
				n += c;
			}
		}
		return n;
	}

	private long gcTimeMs() {
		long n = 0;
		for (GarbageCollectorMXBean gc : gcs) {
			long t = gc.getCollectionTime();
			if (t > 0) {
				n += t;
			}
		}
		return n;
	}
}
