package dev.aiharness.debug;

import dev.aiharness.device.Qwen4MobiModel;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;

import com.mobiinfer.demo.LlamaEngine;

import java.io.File;
import java.util.Locale;

/** Runs in a dedicated app_process with the Lab libraries on its private search path. */
public final class MobiInferQwen4Benchmark {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: MobiInferQwen4Benchmark <root> <prompt> <repeats>");
        }
        int repeats = Integer.parseInt(args[2]);
        if (repeats < 1 || repeats > 4 || args[1].isBlank()) {
            throw new IllegalArgumentException("Expected a nonblank prompt and 1–4 repeats");
        }

        long ram = Os.sysconf(OsConstants._SC_PHYS_PAGES) * Os.sysconf(OsConstants._SC_PAGESIZE);
        if (!Qwen4MobiModel.hasRequiredRam(0L, ram)) {
            throw new IllegalStateException("Qwen4 MobiInfer requires at least 16 GB of RAM");
        }
        Os.setenv("MOBIINFER_OMP_BLOCKTIME_MS", "200", true);
        Os.setenv("MOBIINFER_HTP_SESSIONS", "1", true);
        Os.setenv("LLAMA_MOE_O_DIRECT", "0", true);
        Os.setenv("MOBIINFER_QWEN4_REDMI16", "1", true);
        Os.setenv("MOBIINFER_AIH_BENCH", "1", true);

        File root = new File(args[0]).getAbsoluteFile();
        LlamaEngine engine = new LlamaEngine();
        engine.init(new File(root, "native").getPath());
        String backend = engine.nativeGetActiveBackend();
        System.out.println("backend=" + backend);

        long loadStart = SystemClock.elapsedRealtime();
        check("load", engine.load(new File(root, "qwen4/models/qwen4-les-hexagon.gguf").getPath(),
                new File(root, "qwen4/experts-htp-tiled").getPath(), 10200, 4096));
        try {
            check("prepare", engine.prepare());
            System.out.println("load_prepare_ms=" + (SystemClock.elapsedRealtime() - loadStart));
            for (int run = 1; run <= repeats; run++) {
                if (run > 1) engine.fullReset();
                measure(engine, args[1], run);
            }
        } finally {
            engine.unload();
        }
    }

    private static void measure(LlamaEngine engine, String prompt, int run) {
        check("system prompt", engine.processSystemPrompt("You are a helpful assistant."));
        engine.resetPerformanceStatsNative();
        long start = SystemClock.elapsedRealtime();
        long first = -1;
        check("user prompt", engine.processUserPrompt(prompt, 128));
        String chunk;
        while ((chunk = engine.generateNextToken()) != null) {
            if (first < 0 && !chunk.isEmpty()) first = SystemClock.elapsedRealtime();
        }
        long wall = SystemClock.elapsedRealtime() - start;
        double[] timing = engine.readPerformanceStatsNative();
        if (first < 0 || timing == null || timing.length < 4
                || timing[0] <= 0 || timing[1] <= 0 || timing[2] <= 0 || timing[3] <= 0) {
            throw new IllegalStateException("Native generation returned no text or usable timing");
        }
        System.out.printf(Locale.ROOT,
                "run=%d prompt_tokens=%.0f prompt_ms=%.2f prefill_tps=%.2f decode_tokens=%.0f "
                        + "decode_ms=%.2f decode_tps=%.2f ttft_ms=%d wall_ms=%d%n",
                run, timing[1], timing[0], 1000 * timing[1] / timing[0], timing[3],
                timing[2], 1000 * timing[3] / timing[2], first - start, wall);
    }

    private static void check(String stage, int status) {
        if (status != 0) throw new IllegalStateException(stage + " failed with status " + status);
    }
}
