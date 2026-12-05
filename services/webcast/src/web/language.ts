const english: Record<string, string> = {
    "Castora 网页投屏": "Castora Web Sharing",
    "网页投屏": "Web sharing",
    "尚未连接": "Disconnected",
    "把内容放到大屏上": "Share your screen",
    "输入电视上的投屏码，连接后即可开始。": "Enter the code on your receiver to connect.",
    "电视首页的 8 位投屏码": "8-digit receiver code",
    "连接": "Connect",
    "让电脑和电视连接同一网络。": "Connect your computer and the receiver to the same network.",
    "画质": "Quality",
    "清晰 · 1080P": "Detailed · 1080p",
    "流畅 · 720P": "Smooth · 720p",
    "开始投屏": "Start sharing",
    "断开连接": "Disconnect",
    "在浏览器中选择要分享的内容，可同时分享声音。": "Choose what to share in your browser. Audio sharing depends on the selected source.",
    "静音": "Mute",
    "连接信息": "Connection details",
    "断开连接或关闭页面后，屏幕和声音分享即结束。": "Disconnect or close this page to stop sharing your screen and audio.",
    "正在连接投屏码对应的电视。": "Connecting to your receiver.",
    "点击开始投屏，在浏览器中选择分享内容。": "Select Start sharing, then choose what to share.",
    "请在浏览器中选择要分享的窗口、标签页或屏幕。": "Choose a tab, window or screen in your browser.",
    "等待电视显示画面。": "Waiting for the first frame on the receiver.",
    "电视正在显示你分享的内容。": "Your receiver is showing the shared screen.",
    "正在连接": "Connecting",
    "电视已连接": "Connected",
    "正在选择内容": "Choosing a source",
    "正在准备画面": "Preparing the screen",
    "正在投屏": "Sharing",
    "连接中…": "Connecting…",
    "已连接": "Connected",
    "结束投屏": "Stop sharing",
    "正在连接…": "Connecting…",
    "正在选择…": "Choosing…",
    "已断开，可以输入新投屏码。": "Disconnected. Enter a new code to share again.",
    "连接超时，请确认电视在线后重试。": "Connection timed out. Check that your receiver is online.",
    "服务消息无效，请重新连接。": "Invalid service response. Connect again.",
    "协商失败，请重新投屏。": "Could not negotiate this session. Try sharing again.",
    "连接已断开，请使用电视上的新投屏码重试。": "Disconnected. Enter the new receiver code.",
    "等待分享超时，请重新配对。": "Sharing timed out. Pair again.",
    "投屏码已失效，请输入电视上的新码。": "This code has expired. Enter the new receiver code.",
    "连接设备超过限制，请断开一台设备后重试。": "All sharing slots are in use. End one session and try again.",
    "接收设备暂不支持网页投屏媒体。": "This receiver cannot play browser media.",
    "尝试次数过多，请一分钟后重试。": "Too many attempts. Try again in one minute.",
    "连接超时，请使用电视上的新投屏码重试。": "Connection timed out. Enter a new code from the receiver.",
    "这次连接已失效，请重新输入投屏码。": "The session has expired. Enter the receiver code again.",
    "连接未能完成，请重新输入电视上的投屏码。": "Could not connect. Enter a new receiver code.",
    "电视已结束投屏。": "The receiver ended sharing.",
    "候选地址过多，请重新连接。": "Too many connection candidates. Connect again.",
    "已取消选择，点击开始投屏即可重试。": "Sharing was cancelled. Choose Start sharing to try again.",
    "未能取得画面，请使用支持屏幕共享的浏览器重试。": "Screen capture failed. Try a browser that supports screen sharing.",
    "屏幕或系统声音分享已停止。": "Screen or system audio sharing ended.",
    "浏览器缺少 H.264 或 Opus 编码能力。": "Your browser cannot encode H.264 video or Opus audio.",
    "正在取得画面信息": "Measuring the stream",
    "，浏览器暂时无法自动调整清晰度。": " · Browser quality control unavailable",
    "，已降低清晰度以保持流畅。": " · Quality reduced for smooth playback",
    "，网络较弱，已降低清晰度。": " · Quality reduced for this connection",
    "，优先保持低延迟。": " · Low latency",
    "电视连接已超时。": "Receiver connection timed out.",
    "候选地址过多。": "Too many connection candidates.",
    "局域网连接失败，请检查两端网络和 Wi-Fi 隔离设置。": "LAN connection failed. Check the network and Wi-Fi client isolation.",
    "局域网连接中断。": "LAN connection lost.",
    "投屏连接未能建立，请重新连接后重试。": "Could not start sharing. Connect again.",
    "没有取得画面，请重新选择要分享的内容。": "No video track was received. Choose a source again.",
    "当前画面": "Stream",
    "Castora 网页投屏接收端": "Castora Web receiver"
};
export function label(source: string): string {
    return document.documentElement.lang === 'en' ? english[source] ?? source : source;
}

export function localizePage() {
    if (navigator.language.toLowerCase().startsWith('zh')) return;
    document.documentElement.lang = 'en';
    document.title = label(document.title);
    const walker = document.createTreeWalker(document.querySelector('main')!, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
        const node = walker.currentNode;
        const value = node.textContent ?? '';
        node.textContent = value.replace(value.trim(), label(value.trim()));
    }
    document.querySelectorAll<HTMLElement>('[aria-label]').forEach(el => {
        el.setAttribute('aria-label', label(el.getAttribute('aria-label')!));
    });
}
