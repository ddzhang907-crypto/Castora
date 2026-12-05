const by=id=>document.getElementById(id);
const canvas=by('canvas'),view=by('view'),over=by('over');
const rawPage=query.get('page')||'home',preset=query.get('case')||'ready';
const tv=query.has('form')?query.get('form')==='tv':innerWidth>=900&&innerWidth>innerHeight;
const ui={page:['video','music','photo','end'].includes(rawPage)?'play':['settings','guide'].includes(rawPage)?rawPage:'home',
 remote:tv,modal:'',restore:'',homeFocus:'guide',net:['offline','hotspot','ethernet'].includes(preset)?preset:'wifi',
 enabled:!['off','denied'].includes(preset),grant:preset!=='denied',service:['starting','partial','fail'].includes(preset)?preset:'ready',
 session:preset==='busy'||['video','music','photo','end'].includes(rawPage),
 category:['apps','faq'].includes(query.get('cat'))?query.get('cat'):'apple',source:query.get('source')==='mac'?'mac':'ios',
 step:Math.min(3,Math.max(0,(Number(query.get('step')||1)||1)-1)),issue:0,networkFail:preset==='nohandler'};
let startTimer=0,noticeTimer=0,awaitingNetwork=false;
document.documentElement.lang=en?'en':'zh-CN';
function layout(){
 const r=by('safe').getBoundingClientRect(),land=r.width>r.height;
 const w=land?Math.min(r.width,r.height*16/9):r.width,h=land?w*9/16:r.height;
 const scale=tv&&land?w/960:1, cw=w/scale,ch=h/scale;
 Object.assign(by('stage').style,{width:w+'px',height:h+'px'});
 Object.assign(canvas.style,{width:cw+'px',height:ch+'px',transform:'scale('+scale+')'});
 canvas.dataset.axis=land?'wide':'tall';canvas.dataset.device=tv?'tv':'touch';canvas.dataset.tight=String(cw<730||ch<400);canvas.dataset.small=String(cw<520);
 canvas.classList.toggle('big',query.get('size')==='large');
}
function setRemote(value){ui.remote=value;canvas.classList.toggle('remote',value)}
function btn(act,body,classes='',label='',extra=''){
 return `<button type="button" data-act="${act}" class="${classes}" ${label?'aria-label="'+safeText(label)+'"':''} ${extra}>${body}</button>`;
}
function netButton(){return btn('network',icon(ui.net)+`<span>${terms[ui.net]}</span><span data-tail>${icon('open')}</span>`,'pill ghost network',terms[ui.net]+' · '+t('打开系统网络设置','Open system network settings'))}
function header(home=false){return `<header class="header">${brand()}<nav>${home?netButton()+btn('settings',icon('settings')+'<span class="settings-name">'+terms.settings+'</span>','pill neutral settings',terms.settings):btn('back',icon('left')+terms.back,'pill neutral back')}</nav></header>`;}
function stateKey(){
 if(!ui.grant)return 'denied';if(!ui.enabled)return 'off';if(ui.net==='offline')return 'offline';
 if(ui.session)return 'busy';if(ui.service!=='ready')return ui.service;return ui.net==='hotspot'?'hotspot':'ready';
}
function home(){
 const key=stateKey(),[label,copy]=homeStates[key];
 const act=key==='offline'?'network':(['off','denied','fail'].includes(key)?'enable':'guide');
 const link=act==='network'?t('检查网络','Check network'):act==='enable'?terms.settings:terms.guide;
 const tone=['offline','denied','fail','partial'].includes(key)?'warn':key==='off'?'off':'on';
 return header(true)+`<section class="home"><div class="home-copy"><div class="status" data-tone="${tone}"><i aria-hidden="true"></i>${label}</div><h1 class="device-title">${safeText(demoName)}</h1><p>${safeText(copy)}</p>
 <div class="home-mobile-net">${netButton()}</div><div class="home-actions">${btn(act,link+icon('arrow'),'pill primary')}${act==='guide'?'':btn('guide',terms.guide,'pill neutral')}</div></div>${homeDevices()}</section>`;
}
function settings(){
 const key=stateKey(),on=ui.enabled&&ui.grant&&ui.service!=='fail';
 const hint=key==='off'?t('已关闭。开启后可从兼容应用投送内容。','Off. Turn on to receive media from compatible apps.'):
 key==='fail'?t('接收服务未启动。打开开关以重试。','The receiver could not start. Turn it on to retry.'):
 ['starting','partial','denied','offline'].includes(key)?homeStates[key][1]:t('已开启，允许同一局域网的兼容应用投屏。','On. Compatible apps on your local network can cast here.');
 return header()+`<section class="settings-body"><div class="settings-block"><h1>${terms.settings}</h1><div class="setting-control">
 <span class="setting-icon">${icon('cast')}</span><div class="setting-copy"><h2 id="toggle-label">${terms.toggle}</h2><p id="toggle-hint">${hint}</p></div>
 ${btn('toggle','<span class="track"><i></i></span>','small-switch','',`role="switch" aria-labelledby="toggle-label" aria-describedby="toggle-hint" aria-checked="${on}" aria-busy="${key==='starting'}"`)}</div></div></section>
 <p class="version">${t('软件版本','Version')} 0.1.0</p>`;
}
function pressed(value){return 'aria-pressed="'+value+'"'}
function guide(){
 const cats=['apple','apps','faq'].map(k=>btn('cat-'+k,terms[k],'', '',pressed(ui.category===k))).join('');
 const guideHeader=`<div class="guide-head"><h1>${terms.guide}</h1><nav class="guide-tabs" aria-label="${t('按设备和场景选择','Devices and scenarios')}">${cats}</nav></div>`;
 if(ui.category==='faq')return header()+`<section class="guide-page">${guideHeader}<div class="faq-panel"><div class="faq-list">${faq.map(([q],i)=>btn('issue-'+i,q+icon('right'),i===ui.issue?'active':'','',pressed(ui.issue===i))).join('')}</div><div class="faq-answer">${icon('help')}<h2>${faq[ui.issue][0]}</h2><p>${faq[ui.issue][1]}</p></div></div></section>`;
 const source=ui.category==='apps'?'media':ui.source,[title,desc,fig]=steps[source][ui.step];
 const pickCopy=fig==='pick'?safeText(t('在输出列表中找到「'+demoName+'」，选中后开始播放。','Choose “'+demoName+'” in the output list to start playback.')):'';
 const body=pickCopy||desc;
 const sources=source==='media'?'':`<nav class="source-tabs" aria-label="${terms.apple}">${['ios','mac'].map(k=>btn('src-'+k,terms[k],'','',pressed(ui.source===k))).join('')}</nav>`;
 const dots=Array.from({length:4},(_,i)=>'<i class="'+(i===ui.step?'current':i<ui.step?'past':'')+'"></i>').join('');
 return header()+`<section class="guide-page">${guideHeader}<div class="guide-main"><div class="step-copy">
 <div class="step-eyebrow">${sources}<span class="step-no">${t('步骤','Step')} ${ui.step+1} / 4</span></div><h2>${title}</h2><p>${body}</p>
 <div class="step-actions">${btn('prev',icon('left'),'pill neutral icon-only',terms.prev,ui.step===0?'disabled':'')}${btn('next',(ui.step===3?terms.done:terms.next)+icon(ui.step===3?'check':'right'),'pill primary')}</div></div>
 ${guideFigure(fig,source)}</div><div class="guide-progress" aria-hidden="true">${dots}</div></section>`;
}
function rootFocus(){return ui.page==='home'?(view.querySelector('.home-actions button')?.dataset.act||'guide'):ui.page==='settings'?'toggle':ui.page==='guide'?'cat-'+ui.category:!P.controls?'surface':mainAct()}
function visibles(root){return [...root.querySelectorAll('[data-act]:not([disabled])')].filter(n=>n.getClientRects().length&&(!n.closest('[inert]')))}
function mark(node){canvas.querySelectorAll('[data-current]').forEach(e=>delete e.dataset.current);if(node)node.dataset.current=''}
function actFocus(act){
 const root=ui.modal?over:view,list=visibles(root);
 const node=list.find(n=>n.dataset.act===act)||list.find(n=>n.dataset.act===rootFocus())||list[0];
 if(node){node.focus({preventScroll:true});mark(node);if(!ui.modal&&ui.page!=='play')node.scrollIntoView({block:'nearest',inline:'nearest'});}
}
function announce(msg){by('announcer').textContent=msg}
function paint(act){
 canvas.dataset.page=ui.page;view.innerHTML=ui.page==='home'?home():ui.page==='settings'?settings():ui.page==='guide'?guide():playerMarkup();
 if(ui.page==='play'){updatePlayer();scheduleHide()}
 view.inert=!!ui.modal;
 if(!ui.modal&&(ui.remote||act))actFocus(act||rootFocus());
}
function nav(page,act){if(ui.page==='play'&&page!=='play'){cancelSeek();P.idleSince=null;clearTimeout(P.flash)}ui.page=page;ui.modal='';over.innerHTML='';view.inert=false;paint(act)}
function goHome(origin){nav('home',origin||ui.homeFocus)}
function toast(msg){
 clearTimeout(noticeTimer);over.innerHTML='';const element=document.createElement('div');element.className='toast';element.setAttribute('role','status');element.textContent=msg;over.append(element);
 noticeTimer=setTimeout(()=>{if(element.isConnected)element.remove()},4300);
}
function openModal(type,restore){
 clearTimeout(noticeTimer);P.idleSince=null;if(P.held||P.drag!==null)cancelSeek();
 ui.modal=type;ui.restore=restore||document.activeElement?.dataset.act||rootFocus();view.inert=true;
 let title,body,actions,glyph='end',system=false;
 if(type==='end'){title=t('结束本次投屏？','End this cast?');body=t('本机将停止播放，并返回接收首页。','Playback will stop on this screen and you’ll return to Home.');
 actions=[['cancel',terms.keep,'primary'],['accept',terms.end,'destructive']];}
 else if(type==='disable'){title=t('关闭投屏接收？','Turn off receiving?');body=t('当前投屏将结束。重新开启接收后，其他设备才能投送内容。','The current cast will end. Turn receiving on again to accept new casts.');actions=[['cancel',terms.cancel,'primary'],['accept',t('关闭接收','Turn off'),'destructive']];}
 else if(type==='permission'){system=true;glyph='link';title=t('允许访问局域网？','Allow local network access?');body=t('接收服务需要访问与你连接同一网络的设备。','The receiver needs to communicate with devices on your local network.');actions=[['cancel',t('暂不允许','Not now'),'neutral'],['allow',t('允许','Allow'),'primary']];}
 else {system=true;glyph='wifi';title=t('系统网络设置','System network settings');body=t('选择系统返回结果，查看首页如何刷新。','Choose a return result to preview the refreshed home screen.');actions=[['net-same',terms.back,'neutral'],['net-wifi','Wi-Fi','primary'],['net-hotspot',terms.hotspot,'neutral'],['net-offline',terms.offline,'neutral']];}
 over.innerHTML=`<div class="scrim"><section class="dialog" role="dialog" aria-modal="true" aria-labelledby="pop-title" aria-describedby="pop-note"><div class="pop-glyph">${icon(glyph)}</div>${system?'<div class="system-kind">'+t('系统交接示意','System handoff preview')+'</div>':''}<h2 id="pop-title">${title}</h2><p id="pop-note">${body}</p><div class="dialog-actions" ${type==='network'?'style="flex-wrap:wrap"':''}>${actions.map(([id,label,cls])=>btn(id,label,'pill '+cls)).join('')}</div></section></div>`;
 actFocus(actions[0][0]);
}
function closeModal(){const restore=ui.restore;ui.modal='';over.innerHTML='';view.inert=false;actFocus(restore);if(ui.page==='play')scheduleHide()}
function startServices(){
 clearTimeout(startTimer);ui.enabled=true;ui.service='starting';paint('toggle');
 startTimer=setTimeout(()=>{if(ui.enabled){ui.service='ready';if(['home','settings'].includes(ui.page)&&!ui.modal)paint(ui.page==='settings'?'toggle':undefined)}},680);
}
function toggleSetting(){
 if(ui.enabled&&ui.service==='starting'){clearTimeout(startTimer);ui.enabled=false;ui.service='ready';paint('toggle');return}
 if(!ui.grant){openModal('permission','toggle');return}
 if(!ui.enabled||ui.service==='fail'){startServices();return}
 if(ui.session){openModal('disable','toggle');return}
 ui.enabled=false;ui.service='ready';paint('toggle');
}
function systemReturn(result){
 awaitingNetwork=false;if(ui.modal==='network')closeModal();if(ui.page!=='home')return;
 if(['wifi','offline','ethernet','hotspot'].includes(result))ui.net=result;
 paint('network');if(result==='fail')toast(t('无法打开系统网络设置，请从 Android 设置中检查连接。','Network settings could not open. Check the connection in Android Settings.'));
}
function network(){
 if(ui.networkFail){systemReturn('fail');return}
 if(parent!==window){awaitingNetwork=true;parent.postMessage({castoraR1:'network'},'*')}else openModal('network','network');
}
window.addEventListener('message',ev=>{if(ev.source===parent&&awaitingNetwork&&ev.data?.castoraR1==='returned')systemReturn(ev.data.value)});
function activate(a){
 if(ui.modal){
   if(a==='cancel'){closeModal();return}
   if(a==='allow'){closeModal();ui.grant=true;startServices();return}
   if(a.startsWith('net-')){systemReturn(a.slice(4));return}
   if(a==='accept'){const type=ui.modal;ui.session=false;closeModal();if(type==='disable'){ui.enabled=false;paint('toggle')}else goHome('guide');return}
   return;
 }
 if(ui.page==='play'&&doPlayerAction(a))return;
 switch(a){
 case 'network':network();break;
 case 'settings':case 'enable':ui.homeFocus=a;nav('settings','toggle');break;
 case 'guide':ui.homeFocus='guide';ui.step=0;nav('guide','cat-'+ui.category);break;
 case 'back':goHome();break;
 case 'toggle':toggleSetting();break;
 case 'next':if(ui.step===3)goHome('guide');else{ui.step++;paint('next');announce(steps[ui.category==='apps'?'media':ui.source][ui.step][0])}break;
 case 'prev':if(ui.step>0){ui.step--;paint(ui.step?'prev':'next')}break;
 default:
  if(a.startsWith('cat-')){ui.category=a.slice(4);ui.step=0;paint(a)}
  else if(a.startsWith('src-')){ui.source=a.slice(4);ui.step=0;paint(a)}
  else if(a.startsWith('issue-')){ui.issue=Number(a.slice(6));paint(a);announce(faq[ui.issue][1])}
 }
}
function move(k){
 const root=ui.modal?over:view, active=document.activeElement, candidates=visibles(root).filter(n=>n!==active&&n.dataset.act!=='surface');
 if(!active?.matches('[data-act]')){actFocus(rootFocus());return}
 const r=active.getBoundingClientRect(),cx=r.x+r.width/2,cy=r.y+r.height/2,horiz=['ArrowRight','ArrowLeft'].includes(k),sign=['ArrowLeft','ArrowUp'].includes(k)?-1:1;
 const options=candidates.map(n=>{const v=n.getBoundingClientRect(),dx=v.x+v.width/2-cx,dy=v.y+v.height/2-cy;const forward=sign*(horiz?dx:dy),side=Math.abs(horiz?dy:dx);return{n,forward,score:forward+side*3+(side>Math.max(45,forward)*1.6?1200:0)}});
 const best=options.filter(o=>o.forward>2).sort((a,b)=>a.score-b.score)[0];if(best)actFocus(best.n.dataset.act);
}
document.addEventListener('click',ev=>{const el=ev.target.closest('[data-act]');if(el&&!el.disabled&&el.dataset.act!=='time')activate(el.dataset.act)});
document.addEventListener('pointerdown',()=>setRemote(false),true);
document.addEventListener('focusin',ev=>{if(ev.target.matches('[data-act]'))mark(ev.target)});
document.addEventListener('contextmenu',ev=>{
 if(ui.page==='play'&&!ui.modal){ev.preventDefault();revealControls()}
});
document.addEventListener('keydown',ev=>{
 const k=ev.key;
 if(ui.page==='play'&&(['ContextMenu','Menu','F10'].includes(k)||((!k||k==='Unidentified')&&ev.keyCode===82))){
  ev.preventDefault();if(!ui.modal&&!ev.repeat){setRemote(true);revealControls()}return;
 }
 if(!['ArrowUp','ArrowDown','ArrowLeft','ArrowRight','Enter','Escape','Backspace',' ','Tab'].includes(k))return;
 setRemote(true);
 if(k==='Tab'){
  if(ui.modal){const list=visibles(over),idx=list.indexOf(document.activeElement);ev.preventDefault();actFocus(list[(idx+(ev.shiftKey?-1:1)+list.length)%list.length].dataset.act)}
  else if(ui.page==='play'&&P.controls)scheduleHide();
  return;
 }
 ev.preventDefault();
 if(ui.modal){if(['Escape','Backspace'].includes(k)){if(ui.modal==='network')systemReturn('same');else closeModal()}else if(['Enter',' '].includes(k)){if(!ev.repeat)activate(document.activeElement?.dataset.act||'cancel')}else move(k);return}
 if(ui.page==='play'&&playerKey(k,ev.repeat))return;
 if(['Escape','Backspace'].includes(k)){if(ui.page!=='home')goHome();return}
 if(k==='Enter'||k===' '){if(!ev.repeat&&document.activeElement?.dataset.act)activate(document.activeElement.dataset.act);return}
 move(k);
});
document.addEventListener('keyup',ev=>{if(ui.page==='play'&&['ArrowLeft','ArrowRight'].includes(ev.key)){ev.preventDefault();releaseSeek(ev.key==='ArrowLeft'?-1:1)}});
new ResizeObserver(layout).observe(by('safe'));layout();setRemote(ui.remote);
if(ui.page==='play')setPlayer(rawPage==='end'?'video':rawPage);
paint();
if(rawPage==='end'){P.extra=true;P.controls=true;updatePlayer();openModal('end','end')}
