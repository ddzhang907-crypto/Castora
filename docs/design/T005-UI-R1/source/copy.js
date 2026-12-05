const query = new URLSearchParams(location.search);
const en = query.get('lang') === 'en';
const t = (zh, english) => en ? english : zh;
const demoName = (query.get('name') || '').trim().slice(0,100) || t('客厅电视','Living Room TV');
const safeText = x => String(x).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const terms = {guide:t('投屏指南','Casting guide'),settings:t('设置','Settings'),back:t('返回','Back'),end:t('结束投屏','End cast'),
  cancel:t('取消','Cancel'),keep:t('继续投屏','Keep casting'),off:t('投屏接收已关闭','Receiving is off'),toggle:t('投屏接收','Cast receiving'),
  next:t('下一步','Next'),prev:t('上一步','Previous'),done:t('完成','Done'),illustration:t('操作示意','Illustration'),
  apple:t('Apple 设备','Apple devices'),apps:t('影音应用与设备','Media apps & devices'),faq:t('常见问题','Troubleshooting'),
  ios:'iPhone / iPad',mac:'Mac',media:t('影音应用与设备','Media apps & devices'),local:t('本机播放','Play locally'),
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
 ios:[
 [t('连接同一网络','Join the same network'),t('这条指南适用于播放器的视频投送。将 iPhone 或 iPad 接入接收端所在的局域网，也可加入接收端热点。','For video casting from a player, connect the iPhone or iPad to the receiver’s local network or join its hotspot.'),'network'],
 [t('在视频里打开 AirPlay','Open AirPlay in the video'),t('在支持 AirPlay 视频输出的应用中播放视频，轻点画面显示控件，再选 AirPlay。部分应用把入口放在分享菜单。','Play a video in an app with AirPlay video output. Tap the video to reveal controls and choose AirPlay. Some apps put it under Share.'),'output'],
 [t('选择接收设备','Choose the receiver'),t('在输出列表中选择首页所示的名称。应用需要能传送本机可访问的视频链接。','Choose the name shown on the Castora home screen. The app must provide a video link the receiver can open.'),'pick'],
 [t('切回 iPhone 或 iPad','Return to iPhone or iPad'),t('再次打开视频的 AirPlay 菜单，选择当前 iPhone 或 iPad。也可在接收端的更多控制中结束投屏。','Reopen the video’s AirPlay menu and select the iPhone or iPad. You can also end the cast in More controls on the receiver.'),'end']],
 mac:[
 [t('让 Mac 加入局域网','Connect your Mac'),t('在 Mac 上检查 Wi-Fi 或以太网。它应与接收端连接同一路由器，或已加入接收端热点。','Check Wi-Fi or Ethernet on the Mac. Use the same router as the receiver or join its hotspot.'),'network'],
 [t('打开播放器的输出菜单','Open the player’s output menu'),t('在支持 AirPlay 视频输出的 Mac 播放器中播放视频。将指针移到画面上，在播放控件中点 AirPlay。','Play a video in a Mac player with AirPlay video output. Move the pointer over the video, then click AirPlay in its playback controls.'),'output'],
 [t('选择这块屏幕','Choose this screen'),t('点选与 Castora 首页一致的名称。如列表为空，请先检查该应用是否支持视频链接投送。','Select the name shown on Castora’s home screen. If it is missing, check that the player supports casting a video URL.'),'pick'],
 [t('回到 Mac 播放','Return to the Mac'),t('在播放器的 AirPlay 输出列表切回此 Mac，或在接收屏幕上选择结束投屏。','Switch the player’s AirPlay output back to this Mac, or choose End cast on the receiving screen.'),'end']],
 media:[
 [t('连接同一局域网','Join the same local network'),t('将手机、电脑或影音设备与接收端连接到同一路由器。接收端开热点时，发送设备可直接加入。','Connect the sender and this receiver to the same router. If the receiver hosts a hotspot, join it from the sender.'),'network'],
 [t('在应用里打开投屏','Open casting in the app'),t('在支持 DLNA 的影音应用或设备中打开视频、音乐或照片。找到「投屏」「播放到」或输出设备菜单。','Open a video, song or photo in a DLNA-compatible app or media device. Look for Cast, Play to, or an output-device menu.'),'output'],
 [t('选中这台接收设备','Select this receiver'),t('在播放设备列表中核对首页的设备名并选中。视频、音乐与照片的可用操作随内容而定。','Match the receiver name to the Castora home screen and select it. Available controls depend on the video, song or photo.'),'pick'],
 [t('结束本次投屏','End the cast'),t('在发送应用内选择停止投屏或切回本机播放，也可以从接收端的更多控制中结束。','Choose Stop casting or local playback in the sending app. You can also end the cast in More controls on the receiver.'),'end']]
};
const faq=[
 [t('为什么找不到这台设备？','Why can’t I find the receiver?'),t('保持 Castora 在前台并确认已就绪。检查发送应用的局域网权限，重新打开它的设备列表。','Keep Castora open and check that it is ready. Give the sending app local network access, then reopen its device list.')],
 [t('怎样确认网络相同？','Are both devices on the same network?'),t('点首页网络入口查看系统连接。两端应在同一路由器下，或让发送端加入接收端热点。访客网络可能隔离设备。','Open the network shortcut on Home. Use the same router or join the receiver’s hotspot. Guest networks may isolate devices.')],
 [t('能发现设备，却无法播放？','Why does playback fail?'),t('先结束其他会话，再试普通媒体。需要登录、带版权保护或本机无法解码的内容可能无法投送。','End other sessions, then try a regular media file. Protected content, sign-in links and unsupported formats may not play.')],
 [t('为什么接收功能不可用？','Why is receiving unavailable?'),t('打开投屏接收，允许局域网访问并等待服务就绪。部分服务启动失败时，首页会显示当前可用的方式。','Turn on receiving, allow local network access and wait for the service. Home shows which method is ready if only one starts.')],
 [t('可以投整个 Apple 屏幕吗？','Can I mirror the whole Apple screen?'),t('当前支持兼容播放器的视频链接。整屏镜像和纯音频 AirPlay 尚不可用，请使用应用内的视频输出入口。','Use video-link output in a compatible player. Whole-screen mirroring and audio-only AirPlay are currently unavailable.')]];
function clockLabel(seconds){
 const whole=Math.max(0,Math.floor(seconds)),minutes=Math.floor(whole/60),ss=String(whole%60).padStart(2,'0');
 return minutes<60?minutes+':'+ss:Math.floor(minutes/60)+':'+String(minutes%60).padStart(2,'0')+':'+ss;
}
