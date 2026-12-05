const query = new URLSearchParams(location.search);
const en = query.get('lang') === 'en';
const t = (zh, english) => en ? english : zh;
const demoName = (query.get('name') || '').trim().slice(0,100) || t('客厅电视','Living Room TV');
const safeText = x => String(x).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const terms = {guide:t('投屏指南','Casting guide'),settings:t('设置','Settings'),back:t('返回','Back'),end:t('结束投屏','End cast'),
  cancel:t('取消','Cancel'),keep:t('继续投屏','Keep casting'),off:t('投屏接收已关闭','Receiving is off'),toggle:t('投屏接收','Cast receiving'),
  next:t('下一步','Next'),prev:t('上一步','Previous'),done:t('完成','Done'),illustration:t('操作示意','Illustration'),
  apple:t('Apple 设备','Apple devices'),apps:t('影音应用与设备','Media apps & devices'),faq:t('常见问题','Troubleshooting'),
  appleDevices:t("iPhone、iPad 和 Mac","iPhone, iPad & Mac"),local:t('本机播放','Play locally'),
  wifi:t('Wi-Fi 已连接','Wi-Fi connected'),ethernet:t('有线网络','Ethernet'),hotspot:t('本机热点','Personal hotspot'),
  offline:t('网络未连接','No network'),photo:t('照片','Photo'),video:t('视频','Video'),music:t('音乐','Music')};
const shortTarget=[...demoName].length<=(en?22:12);
const chooseTarget=shortTarget?t('选择「'+demoName+'」。','choose “'+demoName+'”.'):t('选择上方的设备名称。','choose the device name shown above.');
const homeStates = {
 ready:[t('等待投屏','Ready to receive'),t('将发送设备接入同一网络。\n在兼容应用中打开投屏，','Join the same network. In a compatible app, open the casting menu and ')+chooseTarget],
 hotspot:[t('等待投屏','Ready to receive'),t('让发送设备加入本机热点。\n在兼容应用中打开投屏，','Join this device’s hotspot. In a compatible app, open the casting menu and ')+chooseTarget],
 off:[terms.off,t('在设置中开启投屏接收，即可从兼容应用投送内容。','Turn on receiving in Settings to cast from a compatible app.')],
 offline:[t('等待局域网','Waiting for a network'),t('连接 Wi-Fi 或有线网络，也可以让发送设备加入本机热点。','Connect to Wi-Fi or Ethernet, or let the sending device join this device’s hotspot.')],
 starting:[t('正在启动接收','Starting receiver'),t('正在准备局域网接收服务，请稍候。','Preparing the receiver on your local network.')],
 partial:[t('影音接收已就绪','Media receiver ready'),t('DLNA 已就绪，AirPlay 视频接收暂不可用。','DLNA is ready. AirPlay video is currently unavailable.')],
 denied:[t('需要局域网权限','Network permission needed'),t('在设置中开启接收，并在系统提示时允许访问局域网。','Turn on receiving in Settings, then allow local network access when prompted.')],
 fail:[t('接收未启动','Receiver unavailable'),t('请打开设置，重新启动投屏接收。','Open Settings to try starting the receiver again.')],
 busy:[t('正在接收投屏','Cast in progress'),t('这台设备正在播放发送端投送的内容。','This device is playing media from a sender.')]
};
const steps = {
 apple:[
 [t("连接同一网络","Join the same network"),t("AirPlay（隔空播放）可用于屏幕镜像，也可从播放器投送音乐或视频。让两台设备接入同一局域网，或直接加入接收端热点。","AirPlay can mirror your screen or send music and video from a player. Connect both devices to the same local network, or join the receiver’s hotspot."),'network'],
 [t("找到隔空播放入口","Find the AirPlay controls"),t("打开控制中心，选「屏幕镜像」。Mac 点菜单栏右上角，iPhone 或 iPad 通常从右上角下滑。投送音乐或视频，在兼容播放器里点隔空播放。","For Screen Mirroring, open Control Center at the top right on Mac, or swipe down from the top right on most iPhones and iPads. For music and video, use AirPlay in a compatible player."),'output'],
 [t("选择这台接收设备","Choose this receiver"),t("在设备列表中选择「%1$s」。当前可在 Castora 上播放视频，屏幕镜像与纯音频仍在接入。","Select “%1$s” in the device list. Castora can play videos today. Screen mirroring and audio-only playback are still in development."),'pick'],
 [t("结束投送，回到本机","Switch back to your device"),t("从原入口返回。镜像时选「停止镜像」或取消选择接收端。播放音乐或视频时，在隔空播放菜单中切回本机。","Reopen the same control. For mirroring, choose Stop Mirroring or deselect the receiver. For music or video, select your own device in the AirPlay menu."),'end']],
 media:[
 [t("连接同一局域网","Join the same local network"),t("将手机、电脑或影音设备与接收端连接到同一路由器。接收端开热点时，发送设备可直接加入。","Connect the sender and this receiver to the same router. If the receiver hosts a hotspot, join it from the sender."),'network'],
 [t("在应用里打开投屏","Open casting in the app"),t("在支持 DLNA 的影音应用或设备中打开视频、音乐或照片。找到「投屏」「播放到」或输出设备菜单。","Open a video, song or photo in a DLNA-compatible app or media device. Look for Cast, Play to, or an output-device menu."),'output'],
 [t("选中这台接收设备","Select this receiver"),t("在设备列表中选择「%1$s」。播放和停止等操作随内容和发送应用而异。","Select “%1$s” in the device list. Playback controls vary by content and sending app."),'pick'],
 [t("结束本次投屏","End the cast"),t("在发送应用内选择停止投屏或切回本机播放，也可以从接收端的更多控制中结束。","Choose Stop casting or local playback in the sending app. You can also end the cast in More controls on the receiver."),'end']]
};
const faq=[
 [t('为什么找不到这台设备？','Why can’t I find the receiver?'),t('保持 Castora 在前台并确认已就绪。检查发送应用的局域网权限，重新打开它的设备列表。','Keep Castora open and check that it is ready. Give the sending app local network access, then reopen its device list.')],
 [t('怎样确认网络相同？','Are both devices on the same network?'),t('点首页网络入口查看系统连接。两端应在同一路由器下，或让发送端加入接收端热点。访客网络可能隔离设备。','Open the network shortcut on Home. Use the same router or join the receiver’s hotspot. Guest networks may isolate devices.')],
 [t('能发现设备，却无法播放？','Why does playback fail?'),t('先结束其他会话，再试普通媒体。需要登录、带版权保护或本机无法解码的内容可能无法投送。','End other sessions, then try a regular media file. Protected content, sign-in links and unsupported formats may not play.')],
 [t('为什么接收功能不可用？','Why is receiving unavailable?'),t('打开投屏接收，允许局域网访问并等待服务就绪。部分服务启动失败时，首页会显示当前可用的方式。','Turn on receiving, allow local network access and wait for the service. Home shows which method is ready if only one starts.')],
 [t("镜像、音乐和视频从哪里投？","Where do I start mirroring, music or video?"),t("屏幕镜像在控制中心，音乐和视频可从兼容播放器的隔空播放菜单投送。旧款带主屏幕按钮的 iPhone 从屏幕底部上滑打开控制中心。Castora 当前已支持视频链接播放，镜像和纯音频仍在接入。","Open Screen Mirroring in Control Center. For music or video, use AirPlay in a compatible player. On older iPhones with a Home button, swipe up from the bottom to open Control Center. Castora can receive video links today. Mirroring and audio-only playback are still in development.")]];
function clockLabel(seconds){
 const whole=Math.max(0,Math.floor(seconds)),minutes=Math.floor(whole/60),ss=String(whole%60).padStart(2,'0');
 return minutes<60?minutes+':'+ss:Math.floor(minutes/60)+':'+String(minutes%60).padStart(2,'0')+':'+ss;
}
