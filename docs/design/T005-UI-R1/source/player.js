// All clocks and sessions in this HTML file are local design fixtures.
const frameMode=query.get('frame')==='1';
const P={kind:'video',phase:'playing',duration:493,pos:154,controls:true,extra:false,held:null,drag:null,
  commits:0,last:performance.now(),idleSince:null,flash:0,portrait:false,cover:false,noMeta:false};
function setPlayer(kind){
 P.kind=kind;P.phase=['paused','loading','error','ended'].includes(query.get('phase'))?query.get('phase'):'playing';
 P.duration=kind==='music'?216:493;P.pos=kind==='music'?73:154;
 if(query.get('phase')==='live'){P.duration=-1;P.pos=0}
 if(P.phase==='ended')P.pos=P.duration;
 const layer=query.get('layer')||(frameMode||kind==='photo'||!canPlay()?'primary':'hidden');
 P.controls=layer!=='hidden';P.extra=layer==='more';P.held=null;P.drag=null;P.commits=0;P.last=performance.now();
 P.portrait=query.get('format')==='portrait'||kind==='photo';P.cover=query.get('cover')==='yes';P.noMeta=query.get('meta')==='missing';
}
function canSeek(){return P.kind!=='photo' && P.duration>0 && ['playing','paused','ended'].includes(P.phase)}
function canPlay(){return P.kind!=='photo' && ['playing','paused','ended'].includes(P.phase)}
function mainAct(){
 if(canSeek())return 'time';
 if(canPlay())return 'play';
 return P.kind==='photo'||P.extra?'end':'more';
}
function playerMarkup(){
 const track=P.noMeta?terms.music:t('山间来信','Letters from the Ridge'),artist=P.noMeta?'':t('林屿','Lin Yu');
 const media=P.kind==='music'?`<div class="music-body">${vinyl(P.cover)}<div class="track-info"><div class="track-state">${icon('music')}<span id="track-status"></span></div><h1>${track}</h1>${artist?' <p>'+artist+'</p>':''}</div></div>`:
 `<img class="film-frame" src="assets/${P.portrait?'portrait':'film'}.webp" alt="${t('评审用媒体画面','Sample media frame')}">`;
 const surfaceLabel=canPlay()?t('播放或暂停并显示进度','Play or pause and show playback position'):t('显示控制','Show controls');
 return `<section id="player" class="player" data-kind="${P.kind}">${media}${btn('surface','','capture-area',surfaceLabel,'tabindex="-1"')}<div class="media-shade"></div>
 <div class="phase-note" id="phase-note" role="status" hidden></div>
 <div class="feedback" id="pause-mark" aria-hidden="true" hidden>${icon('pause')}</div><div class="feedback pulse" id="feedback" aria-hidden="true" hidden>${icon('play')}</div>
 <div class="transport" id="transport"><div class="first-tier" id="first-tier">${btn('play','','transport-play',t('播放或暂停','Play or pause'))}
 <div class="timeline-col"><div class="slider" id="time" role="slider" tabindex="0" data-act="time" aria-label="${t('播放进度，左右定位，确认播放或暂停','Playback position, left or right to seek, confirm to play or pause')}" aria-valuemin="0">
 <div class="rail"><span class="rail-fill"></span><span class="thumb"></span></div><div class="seek-bubble" hidden id="seek-bubble"></div>
 </div><div class="read-only" id="live-time" hidden></div></div>
 <div class="stamps" id="stamps"><span id="elapsed"></span><span class="time-divider"> / </span><span id="total"></span></div></div>
 <div class="secondary-tier">${btn('more',icon('down'),'reveal',t('展开更多控制','Show more controls'),'aria-expanded="false" aria-controls="extras"')}
 <div class="extra-controls" id="extras" hidden>${btn('end',icon('end')+terms.end,'pill')}</div></div></div></section>`;
}
function statusText(){return {playing:t('正在播放','Now playing'),paused:t('已暂停','Paused'),ended:t('播放结束','Finished'),loading:t('正在载入','Loading'),error:t('无法播放','Playback unavailable')}[P.phase]}
function updateTime(){
 const time=by('time');if(!time||!canSeek())return;
 const cur=P.held?holdPreview(performance.now()):P.drag==null?P.pos:P.drag;
 const pct=100*cur/P.duration;
 time.style.setProperty('--progress',pct+'%');time.style.setProperty('--bubble-x',Math.min(91,Math.max(9,pct))+'%');
 time.setAttribute('aria-valuenow',Math.round(cur));time.setAttribute('aria-valuemax',P.duration);time.setAttribute('aria-valuetext',clockLabel(cur)+' / '+clockLabel(P.duration));
 by('elapsed').textContent=clockLabel(cur);by('total').textContent=clockLabel(P.duration);
 const bubble=by('seek-bubble');bubble.hidden=!(P.held&&performance.now()-P.held.start>=360)&&P.drag==null;
 if(!bubble.hidden)bubble.textContent=clockLabel(cur)+(P.held?'  ·  '+speed(performance.now()-P.held.start)+'×':'');
}
function updatePlayer(){
 const pl=by('player');if(!pl)return;
 pl.dataset.running=String(P.phase==='playing');pl.dataset.controls=String(P.controls);pl.dataset.expanded=String(P.extra);
 by('transport').hidden=!P.controls;by('first-tier').hidden=P.kind==='photo'||['loading','error'].includes(P.phase);
 const play=pl.querySelector('[data-act=play]');play.innerHTML=icon(P.phase==='playing'?'pause':'play');play.setAttribute('aria-label',P.phase==='playing'?t('暂停','Pause'):t('播放','Play'));play.disabled=!canPlay();
 by('time').hidden=!canSeek();by('stamps').hidden=!canSeek();by('live-time').hidden=canSeek()||!canPlay();by('live-time').textContent=t('不可定位','Seeking unavailable');
 const more=pl.querySelector('[data-act=more]');more.hidden=P.kind==='photo'||P.extra;more.setAttribute('aria-expanded',String(P.extra));
 by('extras').hidden=P.kind!=='photo'&&!P.extra;
 by('pause-mark').hidden=P.kind!=='video'||P.phase!=='paused';
 if(P.phase!=='playing'){clearTimeout(P.flash);by('feedback').hidden=true}
 if(by('track-status'))by('track-status').textContent=statusText();
 const note=by('phase-note');note.hidden=!(P.phase==='loading'||P.phase==='error');
 if(!note.hidden)note.innerHTML='<h2>'+statusText()+'</h2><p>'+(P.phase==='loading'?t('正在打开媒体来源。','Opening the media source.'):t('检查发送端的网络和媒体格式，再从发送端重新投送。','Check the sender’s network and media format, then cast again from the sending app.'))+'</p>';
 updateTime();
}
function scheduleHide(){
 const player=by('player');if(!player)return;
 player.dataset.dimmed='false';
 P.idleSince=!frameMode&&P.controls&&!ui.modal&&!P.held&&P.drag===null&&P.kind!=='photo'?performance.now():null;
}
function updateIdle(now){
 if(P.idleSince===null)return;
 const elapsed=now-P.idleSince,player=by('player');
 if(elapsed>=15000){
   hideControls();
 }else if(elapsed>=5000&&player.dataset.dimmed!=='true'){
   player.dataset.dimmed='true';
 }
}
function revealControls(){
 if(P.held||P.drag!==null)cancelSeek();
 P.controls=true;updatePlayer();actFocus(mainAct());scheduleHide();
}
function hideControls(){
 if(P.held||P.drag!==null)cancelSeek();
 P.controls=false;P.extra=false;updatePlayer();actFocus('surface');scheduleHide();
}
function expandControls(){
 P.extra=true;revealControls();
}
function showPlayFlash(){
 if(P.kind!=='video')return;
 const box=by('feedback');clearTimeout(P.flash);box.hidden=false;
 P.flash=setTimeout(()=>{box.hidden=true},870);
}
function togglePlay(){
 if(canPlay()){
   if(P.phase==='playing'){P.phase='paused'}
   else{if(P.phase==='ended')P.pos=0;P.phase='playing';showPlayFlash()}
   P.last=performance.now();announce(statusText());
 }
 revealControls();
}
function speed(ms){return ms<1250?8:ms<2450?24:64}
function holdPreview(now){
 const h=P.held;if(!h)return P.pos;
 const ms=Math.max(0,now-h.start);
 const delta=5 + Math.min(890,Math.max(0,ms-360))*.008 + Math.min(1200,Math.max(0,ms-1250))*.024 + Math.max(0,ms-2450)*.064;
 return Math.min(P.duration,Math.max(0,h.from+h.dir*delta));
}
function startSeek(dir){
 if(!canSeek())return;
 if(P.held&&P.held.dir===dir)return;
 P.drag=null;P.held={dir,start:performance.now(),from:P.pos};P.controls=true;updatePlayer();actFocus('time');scheduleHide();
}
function commitSeek(value){
 if(!canSeek())return;
 P.pos=Math.min(P.duration,Math.max(0,value));P.commits++;P.last=performance.now();
 if(P.phase==='ended'&&P.pos<P.duration)P.phase='paused';
 updatePlayer();announce(clockLabel(P.pos));scheduleHide();
}
function releaseSeek(dir){if(!P.held||P.held.dir!==dir)return;const v=holdPreview(performance.now());P.held=null;commitSeek(v)}
function cancelSeek(){P.held=null;P.drag=null;P.last=performance.now();updateTime()}
function pointerPosition(ev,el){const r=el.querySelector('.rail').getBoundingClientRect();return Math.max(0,Math.min(1,(ev.clientX-r.left)/r.width))*P.duration}
document.addEventListener('pointerdown',ev=>{
 const slider=ev.target.closest('[data-act=time]');if(!slider||!canSeek()||ui.modal||ev.button!==0)return;
 ev.preventDefault();setRemote(false);P.held=null;P.drag=pointerPosition(ev,slider);slider.setPointerCapture(ev.pointerId);slider.focus();scheduleHide();updateTime();
});
document.addEventListener('pointermove',ev=>{if(P.drag!==null&&by('time')){P.drag=pointerPosition(ev,by('time'));updateTime()}});
document.addEventListener('pointerup',ev=>{if(P.drag!==null&&by('time')){const value=pointerPosition(ev,by('time'));P.drag=null;commitSeek(value)}});
document.addEventListener('pointercancel',()=>{if(P.drag!==null){cancelSeek();scheduleHide()}});
window.addEventListener('blur',()=>{if(P.held||P.drag!==null){cancelSeek();scheduleHide()}});
function doPlayerAction(act){
 switch(act){
 case 'surface':case 'time':case 'play':togglePlay();break;
 case 'more':expandControls();break;
 case 'end':openModal('end',act);break;
 default:return false;
 }return true;
}
function playerKey(k,repeat){
 const focused=document.activeElement?.dataset.act;
 if(P.controls)scheduleHide();
 if(k==='Escape'||k==='Backspace'){if(P.extra){hideControls()}else openModal('end',focused||mainAct());return true}
 if(k==='Enter'||k===' '){if(!repeat)doPlayerAction(P.controls&&focused?focused:'surface');return true}
 if(!P.controls){
   if(k==='ArrowLeft'||k==='ArrowRight'){revealControls();startSeek(k==='ArrowLeft'?-1:1);return true}
   if(k==='ArrowUp'||k==='ArrowDown'){revealControls();return true}
 }
 if(!focused&&(k==='ArrowUp'||k==='ArrowDown')){revealControls();return true}
 if(k==='ArrowDown'){
   if(P.kind!=='photo'&&!repeat){if(P.extra)actFocus('end');else expandControls()}
   return true;
 }
 if(k==='ArrowUp'&&(P.extra||P.kind==='photo')){actFocus(mainAct());return true}
 if(P.extra&&focused==='end'&&['ArrowLeft','ArrowRight'].includes(k))return true;
 if(canSeek()&&(k==='ArrowLeft'||k==='ArrowRight')&&(focused==='time'||focused==='play'||focused==='surface')){
   startSeek(k==='ArrowLeft'?-1:1);return true;
 }
 return false;
}
setInterval(()=>{
 if(typeof ui==='undefined'||ui.page!=='play')return;
 const now=performance.now(),delta=(now-P.last)/1000;P.last=now;
 if(!frameMode&&!document.hidden&&!P.held&&P.drag===null&&P.phase==='playing'&&P.duration>0){
   P.pos=Math.min(P.duration,P.pos+delta);
   if(P.pos>=P.duration){
     const wasHidden=!P.controls;P.phase='ended';P.controls=true;updatePlayer();
     if(wasHidden&&!ui.modal)actFocus(mainAct());
     scheduleHide();
   }
 }
 updateIdle(now);
 if(P.controls)updateTime();
},60);
