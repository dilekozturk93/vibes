package be.vibes.testgeneration.experiment.v3;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/**
 * Files and measurements shared by the tasks of {@link V3Runner}: records with one fixed
 * header, memory above a start value, and one row per Java process with the conditions
 * it ran under.
 */
final class Records {

    private static final long START_NANOS = System.nanoTime();

    private Records() {
    }

    static double elapsedMs() {
        return (System.nanoTime() - START_NANOS) / 1_000_000.0;
    }

    static String us(long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1_000.0);
    }

    static String percent(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    /**
     * Opens a record for appending. A file that exists must start with the same header;
     * a file written by another version of the code is refused instead of extended.
     */
    static PrintWriter open(File file, String header) throws IOException {
        if (file.getParentFile() != null) {
            file.getParentFile().mkdirs();
        }
        boolean gz = file.getName().endsWith(".gz");
        if (gz && file.exists() && file.length() > 0) {
            throw new IOException(file + " exists; a compressed record is written once per process");
        }
        boolean writeHeader = !file.exists() || file.length() == 0;
        if (!writeHeader) {
            try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                String first = reader.readLine();
                if (!header.equals(first)) {
                    throw new IOException(file + " was written with another header; move it away first");
                }
            }
        }
        PrintWriter writer = gz
                ? new PrintWriter(new OutputStreamWriter(
                        new GZIPOutputStream(new FileOutputStream(file), true), StandardCharsets.UTF_8))
                : new PrintWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8));
        if (writeHeader) {
            writer.println(header);
        }
        return writer;
    }

    // ------------------------------------------------------------------ memory

    /** Collects garbage, resets the peak counters and returns the heap in use, the start value. */
    static long startMemory() {
        System.gc();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pool.resetPeakUsage();
            }
        }
        return usedHeap();
    }

    /** Peak of the heap since {@link #startMemory()} minus the start value, in kilobytes, never below zero. */
    static long peakAboveStartKb(long start) {
        long peak = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                MemoryUsage usage = pool.getPeakUsage();
                if (usage != null) {
                    peak += usage.getUsed();
                }
            }
        }
        return Math.max(0, peak - start) / 1024;
    }

    static long usedHeap() {
        long used = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                used += pool.getUsage().getUsed();
            }
        }
        return used;
    }

    static long gcTimeMs() {
        long total = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            total += Math.max(0, gc.getCollectionTime());
        }
        return total;
    }

    /** Peak resident set size of this process in kilobytes (Linux), or -1. */
    static long peakRssKb() {
        File status = new File("/proc/self/status");
        if (!status.exists()) {
            return -1;
        }
        try (BufferedReader reader = Files.newBufferedReader(status.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmHWM:")) {
                    return Long.parseLong(line.replaceAll("[^0-9]", ""));
                }
            }
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
        return -1;
    }

    private static String cpuModel() {
        File cpuinfo = new File("/proc/cpuinfo");
        if (!cpuinfo.exists()) {
            return System.getProperty("os.arch", "unknown");
        }
        try (BufferedReader reader = Files.newBufferedReader(cpuinfo.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("model name")) {
                    return line.substring(line.indexOf(':') + 1).trim().replace(';', ',');
                }
            }
        } catch (IOException e) {
            return "unknown";
        }
        return "unknown";
    }

    static final String JVM_HEADER = "Task;SPL;RunID;Shard;FirstProduct;LastProduct;HandledProducts;FailedProducts;"
            + "ElapsedTime(ms);ProcessPeakRSS(kB);AvailableProcessors;CpuModel;Host;Commit;JavaVersion;"
            + "MaxHeap(MB);GcTime(ms);Encoding;Note";

    /** One row per Java process: what it did and under which conditions. */
    static void writeJvmRow(File folder, String task, String spl, int runId, String shard, int first, int last,
                            int handled, int failed, String note) throws IOException {
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        // One file per process: processes that run side by side never write to the same file.
        String pid = java.lang.management.ManagementFactory.getRuntimeMXBean().getName().replaceAll("[^0-9A-Za-z]", "-");
        try (PrintWriter writer = open(new File(new File(folder, "jvm"), "jvm_" + task + "_" + spl + "_run" + runId
                + "_" + shard + "_" + pid + ".csv"), JVM_HEADER)) {
            writer.println(task + ";" + spl + ";" + runId + ";" + shard + ";" + first + ";" + last + ";" + handled
                    + ";" + failed + ";" + String.format(Locale.ROOT, "%.3f", elapsedMs()) + ";" + peakRssKb() + ";"
                    + Runtime.getRuntime().availableProcessors() + ";" + cpuModel() + ";" + host + ";"
                    + System.getenv().getOrDefault("GIT_COMMIT", "unknown") + ";"
                    + System.getProperty("java.version") + ";" + (Runtime.getRuntime().maxMemory() / (1024 * 1024))
                    + ";" + gcTimeMs() + ";" + System.getProperty("file.encoding") + ";"
                    + (note == null ? "" : note.replace(';', ',')));
        }
    }
}
