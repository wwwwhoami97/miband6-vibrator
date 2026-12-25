package com.miband6.vibrator.audio

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * 前景采集服务与 ViewModel 之间的桥：
 * - updates：每帧音频分析结果（只保留最新帧，避免积压）
 * - errors：采集/授权错误
 * - sensitivity：灵敏度 0..1，可在运行中实时调整
 */
object AudioReactiveBus {
    val updates = Channel<AudioUpdate>(Channel.CONFLATED)
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 4)

    @Volatile
    var sensitivity: Float = 0.6f

    fun clearUpdates() {
        while (updates.tryReceive().isSuccess) {
            // 丢弃上一轮的残留帧
        }
    }
}
