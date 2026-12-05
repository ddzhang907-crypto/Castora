"""Exercise an installed Castora debug APK on a dedicated Android emulator via real SSDP/SOAP and media HTTP.
Supply clip.mp4 (seekable, >8 s), song.wav (>8 s), photo.png and the matching ABI's compiled native/tests/android_peer.cpp.
"""
import argparse
import asyncio
import base64
from datetime import timedelta
import ipaddress
import re
import subprocess
import threading
import uuid
from pathlib import Path
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

PKG = "app.castora.receiver.debug"
AV = "urn:schemas-upnp-org:service:AVTransport:1"

from media_fixture import restore_legacy_selection, server, until

def run(args, httpd):
    out=args.output;out.mkdir(parents=True,exist_ok=True)
    def adb(*cmd, data=None, timeout=24):
        return subprocess.run(["adb","-s",args.serial,*cmd],input=data,capture_output=True,check=True,timeout=timeout).stdout
    def shell(*cmd): return adb("shell",*cmd).decode("utf8","replace").strip()
    assert shell("getprop","ro.kernel.qemu")=="1" or shell("getprop","ro.boot.qemu")=="1", "Choose a dedicated emulator"
    remote="/data/local/tmp/castora-dlna-"+uuid.uuid4().hex
    hierarchy=remote+".xml"
    adb("push",str(args.peer),remote);shell("chmod","700",remote)
    def nodes():
        if hierarchy not in shell("uiautomator", "dump", hierarchy):
            return []
        try:
            tree = ET.fromstring(adb("exec-out", "cat", hierarchy))
        except ET.ParseError:
            return []
        return [n for n in tree.iter("node") if n.get("package") == PKG]
    def find(*names):
        return next((n.attrib for n in nodes() if (n.get("text") in names or n.get("content-desc") in names)),None)
    def tap(*names):
        n=until(lambda:find(*names))
        x,y,r,b=map(int,re.findall(r"\d+",n["bounds"]))
        shell("input","tap",str((x+r)//2),str((y+b)//2))
    def capture(name):
        png=adb("exec-out","screencap","-p")
        assert png.startswith(b"\x89PNG")
        (out/(name+".png")).write_bytes(png)
    def open_home():
        shell("input","keyevent","KEYCODE_WAKEUP")
        shell("wm","dismiss-keyguard")
        shell("am","start","-W","-n",PKG+"/app.castora.receiver.MainActivity")
    def toggle():
        tap("Settings","设置")
        tap("Cast receiving","投屏接收")
        shell("input","keyevent","4")
    def preference():
        data=shell("run-as",PKG,"cat","shared_prefs/receiver.xml")
        return ET.fromstring(data)
    def enabled(): return any(n.get("name")=="dlna" and n.get("value")=="true" for n in preference())
    shell("am","force-stop",PKG)
    open_home()
    original=enabled()
    previous_air=any(n.get("name")=="airplay_video" and n.get("value")=="true" for n in preference())
    ready=("Ready to receive","等待投屏","DLNA ready","影音接收已就绪")
    alias=None
    proxy=None
    try:
        if not original:
            if previous_air: toggle()
            toggle()
        until(lambda:find(*ready))
        capture("ready")
        uid=next(n.text for n in preference() if n.get("name")=="uuid")
        route=shell("ip","-4","route","get","10.0.2.2")
        ip=re.search(r"\bsrc ([0-9.]+)",route)[1]
        if args.fixture_alias:
            assert shell("id","-u")=="0", "Use adb root on the dedicated debuggable emulator for this fixture"
            assert args.fixture_alias!=ip and ipaddress.ip_address(args.fixture_alias).is_private
            cmd=adb("shell","ip","addr","add",args.fixture_alias+"/32","dev","lo")
            assert not cmd.strip(), cmd
            alias=args.fixture_alias
            pid=shell(f"{remote} fixture {alias} {httpd.server_port} >{remote}.log 2>&1 </dev/null & echo $!")
            assert pid.isdigit()
            proxy=pid
            until(lambda:"READY" in shell("cat",remote+".log"))
        reply=adb("exec-out",remote,"discover",ip,uid).decode()
        location=re.search(r"(?im)^LOCATION:\s*(http://\S+)",reply)[1]
        target=urlsplit(location)
        assert target.hostname==ip
        def request(method,path,body=b"",headers=None):
            fields={"Host":target.netloc,"Connection":"close","Content-Length":str(len(body)),**(headers or {})}
            msg=f"{method} {path} HTTP/1.1\r\n"+"".join(f"{k}: {v}\r\n" for k,v in fields.items())+"\r\n"
            packet=base64.b64encode(msg.encode()+body).decode("ascii")
            # A guest pipe delivers EOF immediately on every adb version, including Windows hosts.
            raw=adb("exec-out",f"printf %s {packet} | base64 -d | {remote} http {ip} {target.port}")
            # Android 7's linker prints a diagnostic for the NDK's PIE flag before this test executable starts.
            raw=re.sub(rb"\AWARNING: linker: /data/local/tmp/castora-dlna-[a-f0-9]+: unsupported flags DT_FLAGS_1=0x8000001\r?\n",b"",raw)
            assert b"\r\n\r\n" in raw, (method,path,raw[:160])
            head,response=raw.split(b"\r\n\r\n",1)
            return int(head.split()[1]),response
        def action(name,fields=None):
            args_xml="<InstanceID>0</InstanceID>"+"".join(f"<{k}>{escape(v)}</{k}>" for k,v in (fields or {}).items())
            xml=f'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:{name} xmlns:u="{AV}">{args_xml}</u:{name}></s:Body></s:Envelope>'
            status,body=request("POST","/AVTransport/control",xml.encode(),{"SOAPACTION":f'"{AV}#{name}"',"Content-Type":"text/xml"})
            assert status==200,(name,body[:700])
            return ET.fromstring(body)
        def state(): return action("GetTransportInfo").findtext(".//CurrentTransportState")
        def load(file,mime,title):
            url=f"http://{alias or '10.0.2.2'}:{httpd.server_port}/{file}"
            meta=f'<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item><dc:title>{title}</dc:title><upnp:artist>Castora Studio</upnp:artist><res protocolInfo="http-get:*:{mime}:*">{url}</res></item></DIDL-Lite>'
            action("SetAVTransportURI",{"CurrentURI":url,"CurrentURIMetaData":meta})
        def play(): action("Play",{"Speed":"1"})
        desc=ET.fromstring(request("GET","/device.xml")[1])
        assert desc.findtext(".//{*}UDN")=="uuid:"+uid
        print("PASS targeted multicast discovery, device identity and real HTTP description",flush=True)
        for file,mime,title in [("clip.mp4","video/mp4","Dusk Passage"),("song.wav","audio/wav","Inlet No. 4"),("photo.png","image/png","Stillwater")]:
            load(file,mime,title);play()
            until(lambda:state()=="PLAYING")
            until(lambda:any(route=="/"+file for route,_ in httpd.requests))
            if file!="photo.png":
                until(lambda:action("GetPositionInfo").findtext(".//RelTime") not in ("0:00:00",None))
                action("Pause");until(lambda:state()=="PAUSED_PLAYBACK")
                action("Seek",{"Unit":"REL_TIME","Target":"0:00:05"})
                until(lambda:action("GetPositionInfo").findtext(".//RelTime")=="0:00:05")
                base=file.split(".")[0]
                tv="feature:android.software.leanback" in shell("pm","list","features").splitlines()
                def touch_surface():
                    size=re.findall(r"(\d+)x(\d+)",shell("wm","size"))[-1]
                    shell("input","tap",str(int(size[0])//2),str(int(size[1])//2))
                def reveal():
                    if tv: shell("input","keyevent","82")
                    else:
                        touch_surface()
                        until(lambda:state()=="PLAYING")
                        action("Pause")
                        until(lambda:state()=="PAUSED_PLAYBACK")
                reveal()
                until(lambda:find("Playback position","播放进度"))
                capture(base+"-paused")
                if tv:
                    shell("input","keyevent","21")
                    until(lambda:action("GetPositionInfo").findtext(".//RelTime")=="0:00:00")
                    until(lambda:any(n.get("text","").startswith("0:00 / ") for n in nodes()))
                    shell("input","keyevent","22")
                    until(lambda:action("GetPositionInfo").findtext(".//RelTime")=="0:00:05")
                    def seconds(field):
                        h,m,s=map(int,action("GetPositionInfo").findtext(".//"+field).split(":"))
                        return h*3600+m*60+s
                    if seconds("TrackDuration")>=13 and "--duration" in shell("input"):
                        shell("input","keyevent","--duration","1100","22")
                        until(lambda:seconds("RelTime")>10)
                        action("Seek",{"Unit":"REL_TIME","Target":"0:00:05"})
                if tv: shell("input","keyevent","20")
                else: tap("More controls","更多控制")
                until(lambda:find("End session","结束投屏"))
                if tv: shell("input","keyevent","23")
                else: touch_surface()
                until(lambda:state()=="PLAYING")
                touch_surface()
                until(lambda:state()=="PAUSED_PLAYBACK")
                until(lambda:find("End session","结束投屏"))
                assert not find("More controls","更多控制"), "Playback toggle collapsed the expanded menu"
                capture(base+"-expanded")
                until(lambda:not find("End session","结束投屏"),23)
                assert not find("Playback position","播放进度"), "Transport did not auto-hide"
                reveal()
                until(lambda:find("More controls","更多控制"))
                assert not find("End session","结束投屏")
                play();until(lambda:state()=="PLAYING")
            capture(file.split(".")[0]+"-playing")
            if file=="photo.png":
                shell("input","keyevent","4")
                until(lambda:find("End this casting session?","结束本次投屏？"))
                capture("end-confirmation")
                tap("Keep casting","继续投屏")
                assert state()=="PLAYING", "Cancelling end must preserve the session"
                shell("input","keyevent","4")
                until(lambda:find("End this casting session?","结束本次投屏？"))
                tap("End session","结束投屏")
                until(lambda:state()=="NO_MEDIA_PRESENT")
            else: action("Stop")
            print("PASS",file,"decoded/rendered, media fetched, controls and release",flush=True)
        load("missing.mp4","video/mp4","Unavailable source");play()
        until(lambda:action("GetTransportInfo").findtext(".//CurrentTransportStatus")=="ERROR_OCCURRED",40)
        capture("load-error");action("Stop")
        for i in range(5):
            load("photo.png","image/png","Repeat");play();until(lambda:state()=="PLAYING");action("Stop")
        until(lambda:find(*ready))
        print("PASS source failure, local end, five repeat sessions and return to ready",flush=True)
        if args.sender_bridge:
            # An independent desktop control point reaches the LAN-bound app through a loopback-only ADB tunnel.
            from async_upnp_client.aiohttp import AiohttpRequester
            from async_upnp_client.client_factory import UpnpFactory
            from async_upnp_client.profiles.dlna import DmrDevice
            binary=remote+".bridge";log=binary+".port";port=None;pid=None
            try:
                adb("push",str(args.sender_bridge),binary);shell("chmod","700",binary)
                pid=shell(f"{binary} bridge {ip} {target.port} >{log} 2>&1 </dev/null & echo $!")
                assert pid.isdigit()
                guest=until(lambda:next((line for line in shell("cat",log).splitlines() if line.isdigit()),None))
                port=int(adb("forward","tcp:0","tcp:"+guest))
                async def independent():
                    factory=UpnpFactory(AiohttpRequester())
                    device=await factory.async_create_device(f"http://127.0.0.1:{port}/device.xml")
                    dmr=DmrDevice(device,None)
                    url=f"http://{alias or '10.0.2.2'}:{httpd.server_port}/clip.mp4"
                    await dmr.async_set_transport_uri(url,"Dusk Passage",meta_data="")
                    await dmr.async_play()
                    try:
                        until(lambda:state()=="PLAYING" and action("GetPositionInfo").findtext(".//RelTime")!="0:00:00")
                        await dmr.async_pause();until(lambda:state()=="PAUSED_PLAYBACK")
                        await dmr.async_seek_rel_time(timedelta(seconds=7))
                        until(lambda:action("GetPositionInfo").findtext(".//RelTime")=="0:00:07")
                        capture("independent-dmr-paused")
                    finally:await dmr.async_stop()
                asyncio.run(independent())
                print("PASS independent async-upnp-client DMR description, playback, pause, seven-second seek and stop",flush=True)
            finally:
                if port:adb("forward","--remove","tcp:"+str(port))
                if pid and shell("readlink","/proc/"+pid+"/exe")==binary:shell("kill",pid)
                shell("rm","-f",binary,log)
    finally:
        try:
            if not original and (enabled() or previous_air):
                shell("am","force-stop",PKG)
                open_home()
                if previous_air: restore_legacy_selection(args.serial,original,previous_air)
                elif enabled(): toggle()
                assert enabled()==original
        finally:
            if proxy and shell("readlink","/proc/"+proxy+"/exe")==remote: shell("kill",proxy)
            if alias: shell("ip","addr","del",alias+"/32","dev","lo")
            shell("rm","-f",remote,hierarchy,remote+".log")

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sender-bridge",type=Path,help="Run the optional async-upnp-client DMR control point using the Android LAN bridge")
    parser.add_argument("--fixture-alias", type=lambda s:str(ipaddress.IPv4Address(s)),
                        help="An unused address on an isolated emulator LAN for its temporary HTTP media fixture")
    for name in ("serial","media","peer","output"):
        parser.add_argument("--"+name,type=str if name=="serial" else Path,required=True)
    args=parser.parse_args()
    for file in ("clip.mp4","photo.png","song.wav"): assert (args.media/file).is_file(), file
    with server(args.media) as httpd:
        worker=threading.Thread(target=httpd.serve_forever,daemon=True);worker.start()
        try: run(args,httpd)
        finally: httpd.shutdown();worker.join()
