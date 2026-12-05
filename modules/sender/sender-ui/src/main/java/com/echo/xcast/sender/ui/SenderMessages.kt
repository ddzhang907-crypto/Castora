package com.echo.xcast.sender.ui

import android.content.Context
import android.util.Log

/** Legacy protocol/session messages are identifiers here only; never write translated text back to state. */
object SenderMessages {
    private val recent = ArrayDeque<String>()
    fun display(context: Context, message: String): String {
        if (message.isBlank()) return message
        val resource = messageResource(message)
        if (resource != null) return context.getString(resource)
        Regex("接收设备拒绝操作（([0-9]+)）").matchEntire(message)?.let {
            return context.getString(R.string.sender_message_rejected, it.groupValues[1])
        }
        synchronized(recent) {
            if (message !in recent) {
                Log.w("XCastSender", "Unmapped display message: $message")
                recent.addLast(message)
                if (recent.size > 64) recent.removeFirst()
            }
        }
        return context.getString(R.string.sender_message_unknown)
    }
}

internal fun messageResource(message: String): Int? = when (message) {
    "接收端未开始播放，请检查文件格式后重试" -> R.string.sender_message_receiver_not_playing
    "新设备不支持进度跳转，已从头播放" -> R.string.sender_message_seek_unsupported
    "新设备不支持暂停，已开始播放" -> R.string.sender_message_pause_unsupported
    "投屏准备已取消" -> R.string.sender_message_cancelled
    "接收端内容已被更换，本次投屏已结束" -> R.string.sender_message_replaced
    "暂时无法获取播放状态" -> R.string.sender_message_retrying
    "连接已中断，请检查网络后重试" -> R.string.sender_message_disconnected
    "已停止本机供给，接收端未确认停止" -> R.string.sender_message_stop_unconfirmed
    "请连接与电视相同的局域网" -> R.string.sender_message_same_network
    "设备不在当前局域网" -> R.string.sender_message_outside_network
    "设备不支持媒体投屏" -> R.string.sender_message_unsupported
    "设备缺少必要的播放控制能力" -> R.string.sender_message_missing_controls
    "请重新选择设备" -> R.string.sender_message_select_again
    "网络已变化，请重新投屏" -> R.string.sender_message_network_changed
    "此设备不支持该操作" -> R.string.sender_message_unsupported_action
    "设备无法播放此文件" -> R.string.sender_message_unplayable
    "设备提供的地址不在当前局域网" -> R.string.sender_message_outside_address
    "设备响应过长" -> R.string.sender_message_response_long
    "设备响应无效" -> R.string.sender_message_response_invalid
    "文件已不可读取，请重新选择" -> R.string.sender_message_unreadable
    "手机可用空间不足" -> R.string.sender_message_storage_full
    "该文件无法直接读取，请先保存到手机本地" -> R.string.sender_message_save_locally
    "请选择手机中的文件" -> R.string.sender_message_choose_local
    "文件类型不匹配" -> R.string.sender_message_wrong_type
    "反控未开启" -> R.string.sender_message_control_off
    "反控已关闭" -> R.string.sender_message_control_closed
    "此设备不具备系统输入权限，投屏继续" -> R.string.sender_message_control_unavailable
    "已允许本次投屏反控，等待接收端" -> R.string.sender_message_control_waiting
    "首次反控：请在两端核对指纹并确认" -> R.string.sender_message_control_verify
    "接收端正在控制此设备 · 可随时撤销" -> R.string.sender_message_control_active
    "反控已断开，投屏继续" -> R.string.sender_message_control_disconnected
    else -> null
}
