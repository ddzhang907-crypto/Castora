const paths = {
 arrow:'<path d="M4.5 12H19m-5.8-5.6L19 12l-5.8 5.6"/>',
 left:'<path d="m14.6 5.8-6.2 6.2 6.2 6.2"/>',right:'<path d="m9 5.8 6.2 6.2L9 18.2"/>',down:'<path d="m5.5 9 6.5 6.2L18.5 9"/>',up:'<path d="m5.5 15 6.5-6.2 6.5 6.2"/>',
 open:'<path d="M7 17 17.5 6.5M8 6.5h9.5V16"/>',check:'<path d="m4.6 12.4 4.6 4.7 10.1-10.3"/>',
 wifi:'<path d="M2 8.4C7.5 3.8 16.5 3.8 22 8.4M5.5 12.4a10.1 10.1 0 0 1 13 0M9 16a4.6 4.6 0 0 1 6 0"/><circle cx="12" cy="19.4" r="1" fill="currentColor" stroke="none"/>',
 ethernet:'<rect x="3" y="6" width="18" height="12" rx="3"/><path d="M7 8v3m3-3v3m4-3v3m3-3v3"/>',
 hotspot:'<circle cx="12" cy="12" r="2"/><path d="M7.4 7a6.8 6.8 0 0 0 0 10m9.2-10a6.8 6.8 0 0 1 0 10M4.1 4.2a11 11 0 0 0 0 15.6M19.9 4.2a11 11 0 0 1 0 15.6"/>',
 offline:'<path d="M3 4l17 16M9 7a16 16 0 0 1 12 2M3 9l2-1m2 5a9 9 0 0 1 4-1m5 .5 1 1M10 17a4 4 0 0 1 4 0"/><circle cx="12" cy="20" r="1" fill="currentColor"/>',
 settings:'<path d="M4 7h5m5 0h6M4 17h9m5 0h2"/><circle cx="11.5" cy="7" r="2.5"/><circle cx="15.5" cy="17" r="2.5"/>',
 guide:'<path d="M3.8 5.6c3.2-1 5.5-.6 8.2 1.2 2.5-1.8 5.1-2.2 8.2-1.2v13c-3-1-5.8-.5-8.2 1.1-2.7-1.6-5.1-2.1-8.2-1.1zM12 7v12"/>',
 tv:'<rect x="2.5" y="4.5" width="19" height="13.5" rx="2.6"/><path d="M8 20.5h8"/>',
 mirror:'<path d="M16.5 6.5V4.7A1.7 1.7 0 0 0 14.8 3H4.2a1.7 1.7 0 0 0-1.7 1.7v8.6c0 .9.7 1.7 1.7 1.7H6"/><rect x="7.5" y="8" width="14" height="11.5" rx="1.8"/>',
 phone:'<rect x="6" y="2" width="12" height="20" rx="3.2"/><path d="M10 18.8h4"/>',
 laptop:'<rect x="4" y="4.5" width="16" height="12" rx="2"/><path d="M3 17.5h18l1 2H2z"/>',
 cast:'<path d="M3 9V6.5C3 5 4 4 5.5 4h13C20 4 21 5 21 6.5v10c0 1.5-1 2.5-2.5 2.5H13M3.5 12.5a7 7 0 0 1 7 7m-7-3.2a3.8 3.8 0 0 1 3.8 3.8"/><circle cx="3.5" cy="19.7" r="1" fill="currentColor" stroke="none"/>',
 play:'<path d="M7 4.8c0-.7.8-1.2 1.5-.8L20 11.2c.6.3.6 1.2 0 1.6L8.5 20c-.7.4-1.5 0-1.5-.8z" fill="currentColor" stroke="none"/>',
 pause:'<rect x="5.5" y="4" width="4.8" height="16" rx="1.45" fill="currentColor" stroke="none"/><rect x="13.7" y="4" width="4.8" height="16" rx="1.45" fill="currentColor" stroke="none"/>',
 end:'<path d="M3.5 10V6a2 2 0 0 1 2-2H19a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-3M8 20l-5-5m0 0 5-5m-5 5h10"/>',
 music:'<path d="M9 17V6l10-2v11M9 9l10-2"/><ellipse cx="6.5" cy="18" rx="2.5" ry="2"/><ellipse cx="16.5" cy="16" rx="2.5" ry="2"/>',
 alert:'<circle cx="12" cy="12" r="9.4"/><path d="M12 6.6v6.9m0 3v.3"/>',
 link:'<path d="m8.5 15.5 7-7M9.2 6.1l1.2-1.2a5.4 5.4 0 0 1 7.6 7.6l-1.3 1.3M7 10.1l-1.2 1.2a5.4 5.4 0 1 0 7.6 7.6l1.5-1.5"/>',
 help:'<circle cx="12" cy="12" r="9"/><path d="M9.4 9.1a2.8 2.8 0 0 1 5.5.4c0 2-2.9 2.2-2.9 4.5m0 2.5v.3"/>',
 apps:'<rect x="2.6" y="5" width="19" height="14" rx="3"/><path d="m10.5 9 4.5 3-4.5 3z"/>'
};
function icon(key){return `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round">${paths[key]||''}</svg>`;}
function brand(){return `<div class="brand" aria-label="Castora 映界"><svg viewBox="0 0 40 32" aria-hidden="true" fill="none"><path d="M7 19V9.3A5.3 5.3 0 0 1 12.3 4h17.4A5.3 5.3 0 0 1 35 9.3v12.4a5.3 5.3 0 0 1-5.3 5.3H20" stroke="currentColor" stroke-width="3.6" stroke-linecap="round"/><path d="M3 26c2.9-5.7 7.7-9 14.3-9.7M7.4 28.2a13.5 13.5 0 0 1 11-6.7" stroke="currentColor" stroke-width="3" stroke-linecap="round"/></svg><strong>Castora</strong><span>映界</span></div>`;}
function homeDevices(){return `<figure class="devices" role="img" aria-label="${t('手机上的山湖视频投到电视，同一画面出现在两端。','A mountain film on a phone appears on the television.')}">
 <div class="device-ground"></div><div class="television"><div class="tv-glass"></div><div class="tv-stand"></div><div class="tv-foot"></div></div>
 <div class="sender"><div class="handset"><div class="phone-film"></div><div class="phone-mini"><i></i><i></i><b></b></div></div></div>
 <div class="transmit" aria-hidden="true"><svg viewBox="0 0 76 38" fill="none"><path d="M3 31c22 0 24-22 57-22" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-dasharray="1 5"/><path d="m57 4 7 5-7 5" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg></div>
 </figure>`;}
function guideFigure(kind,tab){
 const apple=tab==='apple', target=safeText(demoName);
 let fig='';
 if(kind==='network'){
   fig=`<div class="network-map"><div class="net-line"></div><span>${icon(apple?'laptop':'phone')}</span><span class="router">${icon('wifi')}</span><span>${icon('tv')}</span></div><div class="network-legend">${t('同一局域网','Same local network')}</div>`;
 }else{
   const mirror=t('屏幕镜像','Screen Mirroring'),cast=t('投屏','Cast');
   const row=(glyph,label,chosen)=>`<div class="pickrow${chosen?' chosen':''}">${icon(glyph)}<span>${label}</span></div>`;
   const caption=apple?mirror:t('播放设备','Playback devices');
   let rows=kind==='output'&&apple
      ?row('mirror',mirror,true)+row('music',t('声音','Sound'),false)
      :`<div class="picker-title">${caption}</div>`+(kind==='output'?row('cast',cast,true):row('tv',target,kind==='pick'));
   if(kind==='end'||(!apple&&kind==='pick'))
      rows+=row(apple?'mirror':'phone',apple?t('停止镜像','Stop Mirroring'):terms.local,kind==='end');
   fig=`<div class="guide-output"><div class="guide-menubar"><span>${apple?t('Mac 菜单栏','Mac menu bar'):t('播放器','Media player')}</span>
     <strong>${icon(apple?'settings':'cast')}${apple?t('控制中心','Control Center'):cast}</strong></div><div class="picker">${rows}</div></div>`;
 }
 return `<figure class="diagram d-${kind}" aria-label="${terms.illustration}"><div class="diagram-inner">${fig}</div><figcaption>${terms.illustration}</figcaption></figure>`;
}
function vinyl(cover){
 return `<div class="turntable" role="img" aria-label="${t('唱片与唱针','Record and tonearm')}"><div class="vinyl"><div class="grooves"></div><div class="vinyl-label ${cover?'has-cover':''}"><svg viewBox="0 0 100 100" aria-hidden="true" fill="none"><circle cx="69" cy="34" r="12" fill="#edd4bf"/><g stroke="#edad86" stroke-width="1.2">${[0,1,2,3,4,5,6,7,8,9].map(i=>`<path d="M-8 ${46+i*3}Q24 ${14+i*3} 47 ${47+i*3}T111 ${51+i*3}"/>`).join('')}</g></svg></div><i class="spindle"></i></div>
 <svg class="tonearm" viewBox="0 0 350 265" aria-hidden="true" fill="none"><g class="arm"><path d="M304 36l-14 66q-2 10-9.5 17l-35 36" stroke="#211e24" stroke-opacity=".25" stroke-width="8" stroke-linecap="round" transform="translate(1 3)"/><path d="M304 36l-14 66q-2 10-9.5 17l-35 36" stroke="#514d50" stroke-width="7" stroke-linecap="round"/><path d="M303 36l-14 66q-2 10-9 16l-34 35" stroke="#e9e2d9" stroke-width="3" stroke-linecap="round"/><path d="m251 145-13 14 6 6 14-14z" fill="#252730"/><path d="m239 162-3 3" stroke="#bf795e" stroke-width="2"/></g><circle cx="304" cy="36" r="12" fill="#817c7a"/><circle cx="304" cy="36" r="8" fill="#d7d2cb"/><circle cx="304" cy="36" r="3.7" fill="#8a8786"/></svg></div>`;
}
