"""Record real prototype input and CSS animation. The captions sit outside the product view."""
import base64
from io import BytesIO
from pathlib import Path
import tempfile
import time
import av
from PIL import Image, ImageDraw, ImageFont
from render import ROOT, Browser, key, tap

FPS=15
FONT=ImageFont.truetype(str(Path('C:/Windows/Fonts/msyh.ttc')),18)
SMALL=ImageFont.truetype(str(Path('C:/Windows/Fonts/msyh.ttc')),15)
def shot(b,stream,output,caption):
    raw=b.call('Page.captureScreenshot',format='jpeg',quality=83,fromSurface=True,captureBeyondViewport=False)['data']
    with Image.open(BytesIO(base64.b64decode(raw))) as pic:
        assert pic.size==(960,540)
        im=Image.new('RGB',(1024,576),'#252a34');im.paste(pic,(32,0))
    draw=ImageDraw.Draw(im);draw.text((36,547),'Castora  /  交互原型',fill='#c1c8d4',font=SMALL)
    draw.text((987,544),caption,fill='#f1f3f7',font=FONT,anchor='ra')
    for packet in stream.encode(av.VideoFrame.from_image(im)):output.mux(packet)
def segment(b,stream,output,page,duration,events):
    url=(ROOT/'app.html').as_uri()+'?page='+page+'&form=tv'
    b.show(url,960,540,1);start=time.monotonic();i=0;caption=''
    for n in range(round(duration*FPS)):
        target=start+n/FPS
        if target>time.monotonic():time.sleep(target-time.monotonic())
        while i<len(events) and events[i][0]<=n/FPS:
            _,caption,action=events[i]
            if action:action(b)
            i+=1
        shot(b,stream,output,caption)
def press(k):return lambda b:key(b,k)
if __name__=='__main__':
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        b=Browser(Path(tmp))
        try:
            b.call('Emulation.setFocusEmulationEnabled',enabled=True)
            with av.open(str(ROOT/'controls.mp4'),'w',options={'movflags':'faststart'}) as out:
                st=out.add_stream('libx264',rate=FPS);st.width,st.height=1024,576;st.pix_fmt='yuv420p'
                st.options={'crf':'22','preset':'veryfast'}
                segment(b,st,out,'video',21.5,[
                    (0,'视频播放中',None),(.6,'菜单键　·　当前 / 总时长与进度同排',press('ContextMenu')),
                    (1.8,'向下　·　箭头消失，左侧显示结束投屏',press('ArrowDown')),
                    (2.6,'确认键　·　暂停，底部按钮保留',press('Enter')),
                    (3.35,'轻点画面　·　继续播放，按钮仍在',tap),
                    (4.05,'再次按确认　·　暂停',press('Enter')),
                    (9.35,'闲置 5 秒　·　菜单变淡，仍可操作',None),
                    (19.3,'闲置 15 秒　·　整层隐藏，暂停标记保留',None),
                    (20.1,'确认键　·　恢复播放，下箭头重新出现',press('Enter'))])
                segment(b,st,out,'music',6.5,[(0,'音乐播放中',None),
                    (.6,'轻点画面　·　暂停，唱针抬起',tap),
                    (1.9,'再次轻点　·　播放，唱针落下',tap),
                    (3.15,'点下箭头　·　展开左侧操作',lambda b:tap(b,'more')),
                    (4.55,'轻点画面　·　暂停，底部按钮仍在',tap),
                    (5.6,'确认键　·　继续播放，保持展开',press('Enter'))])
                for packet in st.encode():out.mux(packet)
        finally:b.close()
    with av.open(str(ROOT/'controls.mp4')) as clip:
        samples=[round(t*FPS) for t in [1.2,2.4,5.1,10.4,19.7,20.5,22.7,25.4]]
        sheet=Image.new('RGB',(1024,1152))
        for frames,frame in enumerate(clip.decode(video=0),1):
            if frames-1 in samples:
                index=samples.index(frames-1)
                sheet.paste(frame.to_image().resize((512,288),Image.Resampling.LANCZOS),(index%2*512,index//2*288))
        assert frames==round(21.5*FPS)+round(6.5*FPS)
        sheet.save(ROOT/'qa/motion-review.jpg',quality=92)
        print('PASS browser interaction recording',frames,'frames @',FPS,'fps')
