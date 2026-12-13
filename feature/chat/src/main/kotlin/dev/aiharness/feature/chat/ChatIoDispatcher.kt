package dev.aiharness.feature.chat

import javax.inject.Qualifier

/** 聊天循环用的 IO 调度器；单测注入测试调度器，避免真实线程带来的不确定性。 */
@Qualifier
@Retention(AnnotationRetention.RUNTIME)
annotation class ChatIoDispatcher
