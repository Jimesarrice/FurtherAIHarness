package dev.aiharness.core.engine

/**
 * 可选能力：持有 native/文件资源的引擎（如端侧 llama.cpp）。
 * 聊天层在一次发送结束后调用 unload()，避免模型常驻；云端适配器不实现。
 */
interface UnloadableEngine {
    suspend fun unload()
}
