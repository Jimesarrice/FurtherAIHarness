package com.mobiinfer.demo;

/** Java ABI for the pinned Lab runtime. The exported JNI symbols use this class name. */
public final class LlamaEngine {
    static {
        System.loadLibrary("mobiinfer");
    }

    public native void init(String libraryDirectory);
    public native String nativeGetActiveBackend();
    public native int load(String model, String experts, int budgetMb, int contextSize);
    public native int prepare();
    public native void setEnableThinkingNative(boolean enabled);
    public native int restoreHistory(String[] roles, String[] texts, int[] imageCounts, byte[][] images);
    public native int processSystemPrompt(String prompt);
    public native int processUserPrompt(String prompt, int limit);
    public native int processUserPromptUtf8(byte[] prompt, int limit);
    public native String generateNextToken();
    public native byte[] generateNextTokenUtf8();
    public native int processChatRequestUtf8(byte[] request, int limit);
    public native byte[] generateNextChatEventUtf8();
    public native boolean wasContextTruncatedNative();
    public native void resetPerformanceStatsNative();
    public native double[] readPerformanceStatsNative();
    public native void fullReset();
    public native void unload();
}
