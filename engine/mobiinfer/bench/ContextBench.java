package dev.aiharness.bench;

import android.os.SystemClock;
import android.system.Os;
import com.mobiinfer.demo.LlamaEngine;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** File-backed inputs avoid shell, Binder and clipboard size limits. */
public final class ContextBench {
    private static final String SYSTEM = "You answer questions about an archive using only the supplied records.";
    private static final String HELPFUL_SYSTEM = "You are a helpful assistant.";

    public static void main(String[] args) throws Exception {
        if (args.length < 8 || args.length > 9 || (args.length == 9 && !"padded-short".equals(args[8]))) {
            throw new IllegalArgumentException("native model experts context budget output input requests [padded-short]");
        }
        String archiveSystem = args.length == 9 ? HELPFUL_SYSTEM : SYSTEM;
        int context = Integer.parseInt(args[3]);
        int budget = Integer.parseInt(args[4]);
        int limit = Integer.parseInt(args[5]);
        int requests = Integer.parseInt(args[7]);
        String input = new String(Files.readAllBytes(Paths.get(args[6])), StandardCharsets.UTF_8);
        Os.setenv("MOBIINFER_AIH_BENCH", "1", true);
        Os.setenv("MOBIINFER_OMP_BLOCKTIME_MS", "200", true);
        Os.setenv("MOBIINFER_HTP_SESSIONS", "1", true);
        Os.setenv("LLAMA_MOE_O_DIRECT", "0", true);
        Os.setenv("LLAMA_Q4_TRACE", "0", true);
        LlamaEngine engine = new LlamaEngine();
        engine.init(args[0]);
        String backend = engine.nativeGetActiveBackend();
        System.out.println("backend=" + backend);
        if (!"NPU_HEXAGON".equals(backend)) throw new IllegalStateException("Expected Hexagon");
        long load = SystemClock.elapsedRealtime();
        check("load", engine.load(args[1], args[2], budget, context));
        try {
            check("prepare", engine.prepare());
            System.out.println("load_prepare_ms=" + (SystemClock.elapsedRealtime() - load));
            engine.setEnableThinkingNative(false);
            if (limit > 0) {
                for (int run = 1; run <= requests; run++) {
                    if (run > 1) engine.fullReset();
                    measure(engine, input, limit, run, archiveSystem);
                }
            }
        } finally {
            engine.unload();
        }
    }

    private static void measure(LlamaEngine engine, String input, int limit, int run, String archiveSystem) {
        int separator = input.indexOf("\n---ARCHIVE-END---\n");
        String question = input;
        if (separator >= 0) {
            question = input.substring(separator + "\n---ARCHIVE-END---\n".length());
            check("restore", engine.restoreHistory(new String[]{"system", "user", "assistant"},
                    new String[]{archiveSystem, input.substring(0, separator), "I have read the archive."},
                    new int[]{0, 0, 0}, new byte[0][]));
        } else {
            check("system", engine.processSystemPrompt(HELPFUL_SYSTEM));
        }
        engine.resetPerformanceStatsNative();
        long start = SystemClock.elapsedRealtime();
        long first = -1;
        StringBuilder response = new StringBuilder();
        check("submit", engine.processUserPromptUtf8(question.getBytes(StandardCharsets.UTF_8), limit));
        List<Long> decodeCallsMs = new ArrayList<>();
        while (true) {
            long callStart = SystemClock.elapsedRealtime();
            byte[] chunk = engine.generateNextTokenUtf8();
            long callEnd = SystemClock.elapsedRealtime();
            if (chunk == null) break;
            if (first >= 0) decodeCallsMs.add(callEnd - callStart);
            if (chunk.length == 0) continue;
            if (first < 0) first = callEnd;
            response.append(new String(chunk, StandardCharsets.UTF_8));
        }
        long wall = SystemClock.elapsedRealtime() - start;
        double[] stats = engine.readPerformanceStatsNative();
        boolean truncated = engine.wasContextTruncatedNative();
        System.out.printf(Locale.ROOT, "result=%d prompt_n=%.0f prompt_ms=%.3f decode_n=%.0f decode_ms=%.3f ttft_ms=%d wall_ms=%d truncated=%b%n",
                run, stats[1], stats[0], stats[3], stats[2], first < 0 ? -1 : first - start, wall, truncated);
        System.out.println("response=" + response.toString().replace("\n", "\\n"));
        System.out.println("decode_call_ms=" + decodeCallsMs);
        if (truncated || first < 0 || stats[1] <= 0 || stats[3] <= 0) throw new IllegalStateException("Incomplete generation");
    }

    private static void check(String stage, int code) {
        if (code != 0) throw new IllegalStateException(stage + ": " + code);
    }
}
