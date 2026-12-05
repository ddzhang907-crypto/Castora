"""Exercise the review prototype in Chromium, with real key events and pointer capture."""
import json
import tempfile
import time
from pathlib import Path
from PIL import Image
from render import Browser, ROOT, SIZES, show, event, key, tap, wait

def run(b):
    def focus():return b.js('document.activeElement.dataset.act')
    def expect(v):assert focus()==v,(v,focus())
    def visible(id):return b.js("!!document.getElementById("+json.dumps(id)+")?.getClientRects().length")
    def get(expr):return b.js(expr)
    def click(act):
        rect=b.js("(()=>{const a=[...document.querySelectorAll('[data-act="+act+"]')].find(e=>e.getClientRects().length);a.scrollIntoView({block:'nearest'});return a.getBoundingClientRect().toJSON()})()")
        x,y=rect['x']+rect['width']/2,rect['y']+rect['height']/2
        for event_type in ['mousePressed','mouseReleased']:
            b.call('Input.dispatchMouseEvent',type=event_type,x=x,y=y,button='left',clickCount=1)
    show(b,'tv',{});expect('guide')
    key(b,'ArrowUp');expect('network');key(b,'ArrowRight');expect('settings');key(b,'Enter');expect('toggle')
    assert get("by('view').querySelectorAll('[role=switch]').length===1 && !by('view').querySelector('[data-act=network]') && by('view').querySelector('.version').innerText.includes('0.1.0')")
    key(b,'Enter');assert get("stateKey()")=='off';key(b,'Enter');assert get("stateKey()")=='starting';wait(b,740);assert get("stateKey()")=='ready'
    key(b,'Escape');expect('settings');key(b,'ArrowLeft');expect('network');key(b,'Enter');expect('net-same');click('net-hotspot');expect('network');assert get("stateKey()")=='hotspot'
    show(b,'tv',{'page':'settings','case':'denied'});key(b,'Enter');expect('cancel');key(b,'Enter');assert get("stateKey()")=='denied'
    key(b,'Enter');click('allow');wait(b,750);assert get("stateKey()")=='ready'
    show(b,'tv',{'page':'settings','case':'busy'});key(b,'Enter');expect('cancel');key(b,'Escape');expect('toggle');assert get('ui.session')
    key(b,'Enter');key(b,'ArrowRight');expect('accept');key(b,'Enter');assert not get('ui.session') and get('stateKey()')=='off'
    show(b,'tv',{'case':'nohandler'});click('network');assert get("over.innerText.includes('Android')")
    for preset,want in [('offline','offline'),('starting','starting'),('partial','partial'),('fail','fail')]:
        show(b,'tv',{'case':preset});assert get('stateKey()')==want
    print('PASS single master switch, safe exit, grant/deny and LAN handoff, failure, partial and pending states')
    for cat in ('apple','apps'):
        show(b,'tv',{'page':'guide','cat':cat,'name':'Studio North <TV>'})
        for step in range(4):
            assert get('ui.step')==step
            assert get("by('view').querySelector('figcaption').textContent")=='操作示意'
            if cat=='apple':
                assert get("by('view').querySelector('.device-family').innerText")=='iPhone、iPad 和 Mac'
                if step>0:assert get("by('view').querySelector('.guide-menubar strong').innerText")=='控制中心'
            if step==2:assert get("by('view').querySelector('.chosen').innerText.includes('Studio North <TV>')")
            click('next')
        assert get('ui.page')=='home'
    show(b,'tv',{});key(b,'Enter');expect('cat-apple');key(b,'ArrowRight');expect('cat-apps');key(b,'Enter');assert get('ui.category')=='apps'
    key(b,'ArrowRight');expect('cat-faq');key(b,'Enter');click('issue-4');assert get("by('view').innerText.includes('镜像和纯音频仍在接入')")
    print('PASS eight illustrated steps, shared Apple and media guides, receiver name, D-pad categories and FAQ')
    show(b,'tv',{'page':'video'});expect('time');assert not visible('extras') and visible('time')
    def check_transport():
        assert get("""(()=>{let b=document.querySelector('[data-act=play]'),i=b.querySelector('.icon').getBoundingClientRect(),r=b.getBoundingClientRect();return getComputedStyle(b).backgroundColor==='rgba(0, 0, 0, 0)'&&r.width>=48&&r.height>=48&&i.width<=22})()""")
        assert get("""(()=>{const box=s=>document.querySelector(s).getBoundingClientRect(),
          rail=box('.rail'),icon=box('.transport-play .icon'),e=box('#elapsed'),t=box('#total'),
          arrow=box('.reveal'),stage=box('#stage'),cy=r=>r.y+r.height/2;
          return Math.abs(cy(rail)-cy(icon))<1&&Math.abs(cy(rail)-cy(e))<2&&cy(e)===cy(t)
            &&rail.right<e.left&&t.left>e.right&&t.left-e.right<32&&t.right<=stage.right
            &&Math.abs(arrow.x+arrow.width/2-stage.x-stage.width/2)<1})()""")
    def check_expanded():
        assert visible('extras') and visible('stamps') and not get("document.querySelector('.reveal').getClientRects().length")
        assert get("Array.from(by('extras').querySelectorAll('button'), b=>b.dataset.act)")==['end']
        assert get("Math.abs(document.querySelector('[data-act=end]').getBoundingClientRect().left-by('transport').getBoundingClientRect().left)<1")
    check_transport()
    assert get("by('stamps').textContent")=='2:34 / 8:13'
    key(b,'Enter');assert get('P.phase')=='paused' and visible('pause-mark') and not visible('feedback')
    wait(b,1250);assert visible('pause-mark')
    key(b,'Enter');assert get('P.phase')=='playing' and not visible('pause-mark') and visible('feedback')
    wait(b,1000);assert not visible('feedback') and not visible('pause-mark')
    key(b,'Enter');key(b,'Enter');key(b,'Enter');wait(b,1000);assert visible('pause-mark') and not visible('feedback')
    key(b,'Enter')
    origin=get('P.pos');key(b,'ArrowRight');assert abs(get('P.pos')-origin-5)<.12
    assert get("by('stamps').textContent")=='2:39 / 8:13'
    key(b,'ArrowLeft');assert abs(get('P.pos')-origin)<.12
    commits=get('P.commits');event(b,'ArrowRight')
    for delay,rate in [(490,8),(900,24),(1250,64)]:
        wait(b,delay);assert get("by('seek-bubble').textContent").endswith(str(rate)+'×')
        event(b,'ArrowRight',repeat=True);assert get('P.commits')==commits
    event(b,'ArrowRight',False);assert get('P.commits')==commits+1 and get('P.pos')>origin+30
    prior=get('P.pos');event(b,'ArrowLeft');wait(b,520);event(b,'ArrowLeft',False);assert get('P.pos')<prior-5.5
    b.js('P.pos=2;updateTime()');key(b,'ArrowLeft');assert get('P.pos')==0
    b.js('P.pos=P.duration-2;updateTime()');key(b,'ArrowRight');assert get('P.pos')==get('P.duration')
    b.js('P.pos=154;updateTime()');event(b,'ArrowRight');wait(b,390);b.js("window.dispatchEvent(new Event('blur'))");event(b,'ArrowRight',False);assert get('P.pos')==154 and not get('P.held')
    first_top=get("by('first-tier').getBoundingClientRect().top")
    key(b,'ArrowDown');expect('time');check_expanded()
    assert abs(get("by('first-tier').getBoundingClientRect().top")-first_top)<1
    key(b,'ArrowDown');expect('end')
    assert get("""(()=>{const end=document.querySelector('[data-act=end]'),s=getComputedStyle(end),r=by('stage').getBoundingClientRect();
        return r.bottom-end.getBoundingClientRect().bottom-parseFloat(s.outlineOffset)-parseFloat(s.outlineWidth)>=r.height*.05})()""")
    key(b,'ArrowRight');expect('end');key(b,'Enter');expect('cancel')
    assert get("by('view').inert");key(b,'Tab');expect('accept');key(b,'Tab');expect('cancel');key(b,'Escape');expect('end')
    check_expanded();key(b,'ArrowUp');expect('time');check_expanded()
    key(b,'Escape');expect('surface');assert not visible('transport')
    key(b,'Escape');expect('cancel');key(b,'ArrowRight');key(b,'Enter');expect('guide');assert get('ui.page')=='home'
    print('PASS focus on timeline; 5-second taps, held 8x/24x/64x, key repeats, one seek on release, bounds and blur cancellation')
    print('PASS slim transport glyph, sustained pause, transient resume, left-aligned single menu action, dialog and focus restoration')
    for page in ['video','music']:
        show(b,'tv',{'page':page,'layer':'hidden'})
        key(b,'ContextMenu');expect('time');assert get('P.phase')=='playing' and not visible('extras')
        key(b,'ArrowDown');expect('time');check_expanded()
        key(b,'Enter');assert get('P.phase')=='paused';check_expanded()
        tap(b);expect('time');assert get('P.phase')=='playing';check_expanded()
        origin=get('P.pos');key(b,'ArrowRight');assert abs(get('P.pos')-origin-5)<.12;check_expanded()
        key(b,'ArrowDown');expect('end');key(b,'ArrowUp');expect('time');check_expanded()
        key(b,'F10');assert get('P.phase')=='playing';check_expanded()
        key(b,'Escape');assert not visible('transport')
        key(b,'ContextMenu');expect('time');check_transport();assert not visible('extras')
        show(b,'tv',{'page':page,'layer':'hidden'})
        event(b,'Enter');event(b,'Enter',repeat=True);event(b,'Enter',False);expect('time')
        assert get('P.phase')=='paused' and visible('time')
        key(b,'Enter');assert get('P.phase')=='playing'
        show(b,'phone',{'page':page,'layer':'hidden'})
        tap(b);assert get('P.phase')=='paused' and visible('time') and not visible('extras')
        tap(b);assert get('P.phase')=='playing' and visible('time')
        tap(b,'more');expect('time');check_expanded()
        tap(b);assert get('P.phase')=='paused';check_expanded()
        tap(b);assert get('P.phase')=='playing';check_expanded()
        tap(b,'end');expect('cancel');tap(b,'cancel');expect('end');check_expanded()
    print('PASS video and music keep the action row expanded through OK, surface taps, seeking, focus changes, Menu and exit cancellation; Back dismisses the whole menu')
    for page in ['video','music']:
        show(b,'tv',{'page':page},still=False);assert not visible('transport')
        key(b,'Enter' if page=='video' else 'F10')
        key(b,'ArrowDown');check_expanded()
        if page=='music':
            wait(b,5400)
            assert get("by('player').dataset.dimmed")== 'true' and visible('extras')
            key(b,'ContextMenu');assert get("by('player').dataset.dimmed")=='false';check_expanded()
        elapsed=get("""new Promise((resolve,reject)=>{
          const player=by('player'),transport=by('transport'),start=P.idleSince;
          let dim=0,opacity=0;
          const deadline=setTimeout(()=>{observer.disconnect();reject('Idle deadline missed')},16500);
          const observer=new MutationObserver(()=>{
            const ms=Math.round(performance.now()-start);
            if(player.dataset.dimmed==='true'&&!dim){
              if(by('extras').hidden||!player.querySelector('.reveal').hidden){reject('Dimmed menu collapsed');return}
              dim=ms;setTimeout(()=>opacity=+getComputedStyle(transport).opacity,400)
            }
            if(transport.hidden){clearTimeout(deadline);observer.disconnect();resolve([dim,ms,opacity])}
          });
          observer.observe(player,{attributes:true,attributeFilter:['data-dimmed']});
          observer.observe(transport,{attributes:true,attributeFilter:['hidden']});
        })""")
        dim,hidden,opacity=elapsed
        assert 4990<=dim<5500 and 14990<=hidden<15500 and .59<=opacity<=.65,elapsed
        assert not visible('transport') and not get('P.extra');expect('surface')
        if page=='video':
            assert visible('pause-mark') and get('P.phase')=='paused'
            tap(b);assert not visible('pause-mark') and visible('feedback')
        else:
            assert get('P.phase')=='playing'
            key(b,'Enter');assert get('P.phase')=='paused'
        expect('time');check_transport();assert visible('stamps') and not visible('extras')
        print(f'PASS {page} idle since last input: dimmed at {dim} ms (opacity {opacity}), hidden at {hidden} ms; one input restores the primary row')
    show(b,'tv',{'page':'video','phase':'live'});expect('play');assert not visible('time') and not visible('stamps')
    pos=get('P.pos');key(b,'ArrowLeft');assert get('P.pos')==pos;key(b,'ArrowDown');expect('play');key(b,'ArrowDown');expect('end');assert get("by('extras').querySelectorAll('button').length")==1
    for phase in ['loading','error']:
        show(b,'tv',{'page':'video','phase':phase});assert visible('phase-note') and not visible('first-tier')
        key(b,'ArrowDown');expect('end')
    show(b,'tv',{'page':'photo'});expect('end');assert not visible('first-tier') and get("getComputedStyle(document.querySelector('.film-frame')).objectFit")=='contain'
    show(b,'tv',{'page':'video','phase':'paused','layer':'more'});expect('time');assert visible('pause-mark');key(b,'ArrowDown');expect('end')
    key(b,'Enter');key(b,'Escape');expect('end');assert visible('pause-mark')
    show(b,'tv',{'page':'video','layer':'more'},still=False);key(b,'ArrowDown');expect('end')
    get('P.pos=P.duration-.01');wait(b,160);assert get('P.phase')=='ended';expect('end');check_expanded()
    show(b,'tv',{'page':'music'});expect('time');check_transport()
    assert get("by('stamps').textContent")=='1:13 / 3:36'
    assert get("getComputedStyle(document.querySelector('.vinyl-label')).animationPlayState")=='running'
    key(b,'Enter');wait(b,620);assert get("getComputedStyle(document.querySelector('.vinyl-label')).animationPlayState")=='paused' and not visible('pause-mark')
    lifted=get("getComputedStyle(document.querySelector('.arm')).transform");key(b,'Enter');wait(b,600)
    assert get("getComputedStyle(document.querySelector('.arm')).transform")!=lifted
    show(b,'phone',{'page':'music','meta':'missing','lang':'en'});assert get("document.querySelector('.track-info h1').innerText")=='Music' and not get("document.querySelector('.track-info p')!=null")
    show(b,'phone',{'page':'video'});click('play');wait(b,1100);assert visible('pause-mark')
    click('play');assert visible('feedback') and not visible('pause-mark')
    r=get("document.querySelector('.rail').getBoundingClientRect().toJSON()");y=r['y']+2
    b.call('Input.dispatchMouseEvent',type='mousePressed',x=r['x']+r['width']*.2,y=y,button='left',clickCount=1)
    b.call('Input.dispatchMouseEvent',type='mouseMoved',x=r['x']+r['width']*.7,y=y,buttons=1)
    assert get('P.commits')==0 and get('P.drag')>0
    b.call('Input.dispatchMouseEvent',type='mouseReleased',x=r['x']+r['width']*.7,y=y,button='left',clickCount=1)
    assert get('P.commits')==1 and abs(get('P.pos/P.duration')-.7)<.01 and get('P.phase')=='playing'
    print('PASS idle/wake, live and error states, photo fit, rotating record, arm up/down, missing metadata and touch drag')
    for size in SIZES:
        w,h,_=SIZES[size]
        for page in ['home','settings','guide','video','music','end']:
            show(b,size,{'page':page,'lang':'en','size':'large','name':'North Studio / Casting and Screening Room'})
            x,y,sw,sh=get("(()=>{const r=by('stage').getBoundingClientRect();return [r.x,r.y,r.width,r.height]})()")
            if w>h:assert abs(sw/sh-16/9)<.0001 and abs((w-sw)/2-x)<.06 and abs((h-sh)/2-y)<.06,(size,page)
            else:assert [x,y,sw,sh]==[0,0,w,h]
            if page in ['music','video']:
                b.js('P.pos=3723;P.duration=8200;updateTime()')
                assert get("by('stamps').textContent")=='1:02:03 / 2:16:40'
                check_transport()
            assert get("view.scrollWidth <= view.clientWidth+1"),(size,page,'horizontal overflow',get('view.scrollWidth'),get('view.clientWidth'))
            if size!='tv':
                small=get("[...canvas.querySelectorAll('button:not(:disabled),.slider')].filter(n=>n.offsetWidth&&n.offsetHeight&&n.getBoundingClientRect().height<47.95).map(n=>n.dataset.act)")
                assert not small,(size,page,small)
    b.call('Emulation.setEmulatedMedia',features=[{'name':'prefers-reduced-motion','value':'reduce'}])
    show(b,'tv',{'page':'music'});assert get("getComputedStyle(document.querySelector('.vinyl-label')).animationName")=='none'
    b.call('Emulation.setEmulatedMedia',features=[])
    for file,size,xy in [('wide',(2400,1080),[(239,540),(240,540),(2159,540),(2160,540)]),('tablet',(1600,1200),[(800,149),(800,150),(800,1049),(800,1050)])]:
        with Image.open(ROOT/'frames'/(file+'.png')) as im:
            assert im.size==size and [im.getpixel(p)[:3]==(23,26,32) for p in xy]==[True,False,False,True]
    print('PASS six screen sizes, six pages in large English, 48px touch height, 16:9 pixel mattes, independent portrait and reduced motion')

def workbench(b):
    b.call('Emulation.setDeviceMetricsOverride',width=1336,height=900,deviceScaleFactor=1,mobile=False)
    b.call('Page.navigate',url=(ROOT/'index.html').as_uri())
    def inner(expr):
        frame=b.call('Page.getFrameTree')['frameTree']['childFrames'][0]['frame']['id']
        world=b.call('Page.createIsolatedWorld',frameId=frame,worldName='review-check')['executionContextId']
        return b.call('Runtime.evaluate',expression=expr,contextId=world,returnByValue=True)['result'].get('value')
    def until(fn):
        for _ in range(70):
            try:
                if fn():return
            except (RuntimeError,KeyError,IndexError):pass
            time.sleep(.08)
        raise AssertionError('Offline workbench did not reach expected state')
    until(lambda:inner("!!document.querySelector('.device-title')"))
    assert b.js("document.querySelectorAll('#routes button').length")==6
    assert b.js("Promise.all(Array.from(document.querySelectorAll('#gallery img'),i=>{i.loading='eager';return i.decode()})).then(a=>a.length)")==19
    b.capture(ROOT/'qa/workbench.png',(1336,900))
    inner("document.querySelector('[data-act=network]').click()");until(lambda:b.js("document.querySelector('#system').open"))
    b.js("document.querySelector('#system [value=hotspot]').click()")
    until(lambda:inner("document.querySelector('[data-act=network]').innerText.includes('本机热点')"))
    assert inner("document.activeElement.dataset.act")=='network'
    b.js("document.querySelector('[data-route=music]').click()")
    until(lambda:inner("!!document.querySelector('.turntable')"))
    until(lambda:b.js("document.activeElement.id==='preview'"))
    assert inner("document.querySelector('#transport').hidden")
    key(b,'F10')
    until(lambda:inner("document.activeElement.dataset.act==='time'"))
    assert inner("document.querySelector('#player').dataset.running==='true' && document.querySelector('#extras').hidden")
    key(b,'Enter');assert inner("document.querySelector('#player').dataset.running==='false'")
    b.js("const f=document.getElementById('device');f.value='wide';f.dispatchEvent(new Event('change'))")
    until(lambda:inner("document.getElementById('stage').getBoundingClientRect().width===640"))
    assert inner("document.getElementById('stage').getBoundingClientRect().left")==80
    print('PASS offline entry, all 19 frames decode, iframe system handoff, immediate F10/OK from the viewer and 16:9 device switching')

if __name__=='__main__':
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        b=Browser(Path(tmp))
        try:
            b.call('Emulation.setFocusEmulationEnabled',enabled=True)
            run(b);workbench(b)
        finally:b.close()
