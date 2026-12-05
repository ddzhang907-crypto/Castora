package com.echo.xcast.sender.ui

import org.junit.Assert.*
import org.junit.Test

class SenderMessagesTest {
    @Test fun retryAndReplacementRemainDistinctPresentationMessages() {
        assertEquals(R.string.sender_message_retrying, messageResource("暂时无法获取播放状态"))
        assertEquals(R.string.sender_message_replaced, messageResource("接收端内容已被更换，本次投屏已结束"))
        assertEquals(R.string.sender_message_stop_unconfirmed, messageResource("已停止本机供给，接收端未确认停止"))
    }

    @Test fun unknownMessagesAndUserContentAreNotInterpretedAsState() {
        assertNull(messageResource("Living room TV"))
        assertNull(messageResource("我的旅行照片.jpg"))
        assertNull(messageResource("暂时无法获取播放状态: external detail"))
        assertNull(messageResource(""))
    }
}
