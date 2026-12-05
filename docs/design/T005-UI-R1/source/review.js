const get=id=>document.getElementById(id);
const pages={home:'首页',settings:'设置',guide:'投屏指南',video:'视频播放',music:'音乐播放',end:'退出弹框'};
const reception=[['等待投屏',{}],['本机热点',{case:'hotspot'}],['网络断开',{case:'offline'}],['已关闭',{case:'off'}],['需要权限',{case:'denied'}],['启动失败',{case:'fail'}],['仅 DLNA 就绪',{case:'partial'}],['启动中',{case:'starting'}],['已有会话',{case:'busy'}],['系统设置不可用',{case:'nohandler'}]];
const scenes={home:reception,settings:reception.slice(0,-1),guide:[
 ['iPhone / iPad · 网络',{source:'ios'}],['iPhone / iPad · 播放器入口',{source:'ios',step:2}],['iPhone / iPad · 选设备',{source:'ios',step:3}],['Mac · 播放器入口',{source:'mac',step:2}],['Mac · 选设备',{source:'mac',step:3}],['影音应用 · 如何投送',{cat:'apps',step:2}],['影音应用 · 结束投送',{cat:'apps',step:4}],['常见问题',{cat:'faq'}]],
 video:[['播放中',{}],['一级进度行',{layer:'primary'}],['更多控制',{layer:'more'}],['已暂停',{phase:'paused',layer:'primary'}],['无可定位时长',{phase:'live',layer:'primary'}],['加载中',{phase:'loading'}],['来源或格式错误',{phase:'error'}],['竖幅媒体',{format:'portrait'}],['照片',{page:'photo'}]],
 music:[['播放中 · 自绘唱标',{}],['一级进度行',{layer:'primary'}],['有封面时',{cover:'yes'}],['暂停 · 唱针抬起',{phase:'paused',layer:'primary'}],['缺少曲目信息',{meta:'missing'}],['更多控制',{layer:'more'}]],end:[['默认继续投屏',{}],['暂停时退出',{phase:'paused'}]]};
const sizes={tv:[960,540,'tv','1920 × 1080 · 16:9'],wide:[800,360,'touch','2400 × 1080 · 16:9 有效区居中，左右各留 240 px'],tablet:[800,600,'touch','1600 × 1200 · 16:9 有效区居中，上下各留 150 px'],phone:[390,844,'touch','390 × 844 · 手机竖屏'],tall:[768,1024,'touch','768 × 1024 · 平板竖屏']};
const shots=[['home','电视首页'],['settings','接收设置'],['guide','iPhone / iPad 选择接收设备'],['video','视频 · 一级控制'],['music','音乐 · 唱片播放中'],['end','退出投屏确认'],['video-more','视频 · 更多控制'],['video-pause','视频 · 暂停标记常驻'],['video-play','视频 · 恢复播放反馈'],['video-seek','视频 · 长按定位'],['music-paused','音乐 · 唱针抬起'],['guide-mac','Mac · 播放器入口'],['guide-dlna','影音应用 · 投送'],['guide-faq','常见问题'],['music-en','音乐 · English'],['phone','手机竖屏首页'],['phone-music','手机音乐页'],['wide','超宽手机横屏'],['tablet','4:3 平板横屏']];
const frame=get('preview'),bench=get('bench');
let page=Object.hasOwn(pages,location.hash.slice(1))?location.hash.slice(1):'home';
function fitFrame(){
 const [w,h,,label]=sizes[get('device').value],s=Math.min(bench.clientWidth/w,bench.clientHeight/h);
 Object.assign(frame.style,{width:w+'px',height:h+'px',transform:'scale('+s+')'});
 Object.assign(get('sizer').style,{width:w*s+'px',height:h*s+'px'});get('ratio').textContent=label;
}
function load(){
 const opt=scenes[page][Number(get('scene').value)||0][1];
 const params=new URLSearchParams({page,form:sizes[get('device').value][2],lang:get('language').value,size:get('size').value,...opt});
 const custom=get('name').value.trim();if(custom)params.set('name',custom);
 const url='app.html?'+params;frame.src=url;get('open').href=url;fitFrame();
 get('keys').textContent=['video','music'].includes(page)?'点画面或按 Enter 播放／暂停。F10 唤出进度，左右定位。向下展开，再向下选中「结束投屏」。':'点入画面后，可用方向键、Enter 确认、Esc 返回。';
}
function choose(next){
 page=next;history.replaceState(null,'','#'+page);
 get('routes').innerHTML=Object.entries(pages).map(([id,label])=>`<button data-route="${id}" aria-pressed="${id===page}">${label}</button>`).join('');
 get('scene').innerHTML=scenes[page].map(([label],i)=>`<option value="${i}">${label}</option>`).join('');load();
}
frame.addEventListener('load',()=>{if(page==='video'||page==='music')frame.focus({preventScroll:true})});
get('routes').addEventListener('click',e=>{if(e.target.dataset.route)choose(e.target.dataset.route)});
['device','scene','language','size','name'].forEach(id=>get(id).addEventListener('change',load));
window.addEventListener('hashchange',()=>{const key=location.hash.slice(1);if(pages[key])choose(key)});
get('gallery').innerHTML=shots.map(([f,label])=>`<a href="frames/${f}.png" target="_blank" rel="noopener"><img src="frames/${f}.png" alt="${label}" loading="lazy"><span>${label}</span></a>`).join('');
const dialog=get('system');
window.addEventListener('message',ev=>{if(ev.source===frame.contentWindow&&ev.data?.castoraR1==='network'&&!dialog.open){dialog.returnValue='same';dialog.showModal()}});
dialog.addEventListener('close',()=>{frame.focus();frame.contentWindow.postMessage({castoraR1:'returned',value:dialog.returnValue||'same'},'*')});
new ResizeObserver(fitFrame).observe(bench);choose(page);
