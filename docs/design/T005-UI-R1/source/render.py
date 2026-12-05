"""Offline design-frame export. Real Android code and sessions are outside this prototype."""
from pathlib import Path
import sys
import tempfile
from urllib.parse import urlencode
from chromium import Browser

ROOT = Path(__file__).resolve().parents[1]
SIZES = {'tv':(960,540,2),'phone':(390,844,2),'wide':(800,360,3),'tablet':(800,600,2),'small':(375,667,1),'tall':(768,1024,1)}
CASES = {
 'home':('tv',{}),'settings':('tv',{'page':'settings'}),
 'guide':('tv',{'page':'guide','step':3}),'video':('tv',{'page':'video'}),'music':('tv',{'page':'music'}),
 'end':('tv',{'page':'end'}),'video-more':('tv',{'page':'video'}),
 'video-pause':('tv',{'page':'video'}),'video-play':('tv',{'page':'video','phase':'paused'}),
 'video-seek':('tv',{'page':'video'}),'music-paused':('tv',{'page':'music'}),
 'guide-mac':('tv',{'page':'guide','source':'mac','step':2}),
 'guide-dlna':('tv',{'page':'guide','cat':'apps','step':2}),
 'guide-faq':('tv',{'page':'guide','cat':'faq'}),
 'music-en':('tv',{'page':'music','lang':'en','cover':'yes'}),
 'phone':('phone',{}),'phone-music':('phone',{'page':'music'}),
 'wide':('wide',{}),'tablet':('tablet',{'page':'guide','cat':'apps','step':3})
}
CODES={'ArrowDown':40,'ArrowUp':38,'ArrowLeft':37,'ArrowRight':39,'Enter':13,'Escape':27,'Tab':9,' ':32,'ContextMenu':93,'F10':121}
def event(b,k,press=True,repeat=False):
    b.call('Input.dispatchKeyEvent',type='keyDown' if press else 'keyUp',key=k,code=k if k!=' ' else 'Space',
           windowsVirtualKeyCode=CODES[k],nativeVirtualKeyCode=CODES[k],autoRepeat=repeat)
def key(b,k):
    event(b,k);event(b,k,False)

def tap(b,act='surface'):
    rect=b.js("document.querySelector('[data-act="+act+"]').getBoundingClientRect().toJSON()")
    point={'x':rect['x']+rect['width']/2,'y':rect['y']+rect['height']/2}
    b.call('Emulation.setTouchEmulationEnabled',enabled=True)
    b.call('Input.dispatchTouchEvent',type='touchStart',touchPoints=[point])
    b.call('Input.dispatchTouchEvent',type='touchEnd',touchPoints=[])
def wait(b,ms):
    b.js('new Promise(r=>setTimeout(r,'+str(ms)+'))')
def show(b,size,opts,still=True):
    w,h,d=SIZES[size]
    q={'form':'tv' if size=='tv' else 'touch',**opts}
    if still:q['frame']='1'
    b.show((ROOT/'app.html').as_uri()+'?'+urlencode(q),w,h,d)
    b.js("document.fonts.ready.then(()=>!!document.querySelector('#view [data-act]'))")
    assert b.js("document.querySelector('#view').children.length")>0
    return w*d,h*d
def render(b,name,size,opts):
    dims=show(b,size,opts)
    if name=='video-more':key(b,'ArrowDown')
    elif name in ['video-pause','video-play','music-paused']:key(b,'Enter')
    elif name=='video-seek':event(b,'ArrowRight');wait(b,2650)
    elif name in ['guide','guide-mac','guide-dlna']:b.js("actFocus('next')")
    elif name=='guide-faq':b.js("activate('issue-1')")
    wait(b,1350 if name=='video-pause' else 410 if name=='music-paused' else 200)
    b.capture(ROOT/'frames'/(name+'.png'),dims)
    if name=='video-seek':event(b,'ArrowRight',False)
    print(name,dims,flush=True)
def boards(b):
    for name in ['overview','player','ratio']:
        url=(ROOT/'source/boards.html').as_uri()+'?board='+name
        b.show(url,1840,800);h=b.js("Math.ceil(document.querySelector('main').getBoundingClientRect().height)")
        b.show(url,1840,h);b.capture(ROOT/(name+'.png'),(1840,h))
if __name__=='__main__':
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as temp:
        b=Browser(Path(temp))
        try:
            b.call('Emulation.setFocusEmulationEnabled',enabled=True)
            for name,(size,opts) in CASES.items():
                if len(sys.argv)==1 or name in sys.argv:render(b,name,size,opts)
            if len(sys.argv)==1 or 'boards' in sys.argv:boards(b)
        finally:b.close()
