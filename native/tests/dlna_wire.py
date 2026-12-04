"""Drive the host fixture through real SSDP, HTTP, SOAP and event subscription sockets."""
from http.client import HTTPConnection
import socket
import subprocess
import sys
import xml.etree.ElementTree as ET
from contextlib import closing

HOST = "127.0.0.1"
AV = "urn:schemas-upnp-org:service:AVTransport:1"

def verify(port):
    def http(method, path, body=None, headers=None):
        with closing(HTTPConnection(HOST, port, timeout=4)) as conn:
            conn.request(method, path, body, headers or {})
            response = conn.getresponse()
            return response.status, dict(response.getheaders()), response.read()

    def soap(action, args=""):
        env = f'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:{action} xmlns:u="{AV}"><InstanceID>0</InstanceID>{args}</u:{action}></s:Body></s:Envelope>'
        status, _, body = http("POST", "/AVTransport/control", env, {"SOAPACTION": f'"{AV}#{action}"'})
        assert status == 200, body
        return ET.fromstring(body)

    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind((HOST,0))
        udp.settimeout(3)
        udp.setsockopt(socket.IPPROTO_IP,socket.IP_MULTICAST_IF,socket.inet_aton(HOST))
        udp.sendto(b'M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: "ssdp:discover"\r\nMX: 1\r\nST: upnp:rootdevice\r\n\r\n',("239.255.255.250",1900))
        reply = udp.recv(4096)
        assert f"http://{HOST}:{port}/device.xml".encode() in reply, reply
    xml = ET.fromstring(http("GET","/device.xml")[2])
    for node in xml.findall(".//{*}SCPDURL"):
        assert ET.fromstring(http("GET",node.text)[2]).find(".//{*}action") is not None
    with socket.socket() as listener:
        listener.bind((HOST,0)); listener.listen(); listener.settimeout(4)
        path="/AVTransport/events"
        cb=f"<http://{HOST}:{listener.getsockname()[1]}/events>"
        assert http("SUBSCRIBE",path,headers={"CALLBACK":"<http://192.0.2.8:9001/x>","NT":"upnp:event"})[0]==412
        status, headers, _=http("SUBSCRIBE",path,headers={"CALLBACK":cb,"NT":"upnp:event","TIMEOUT":"Second-20"})
        assert status==200 and headers["SID"].startswith("uuid:")
        def event(seq):
            with listener.accept()[0] as conn, conn.makefile("rb") as stream:
                assert stream.readline().startswith(b"NOTIFY /events")
                hdr={}
                for line in iter(stream.readline,b"\r\n"):
                    k,v=line.decode().split(":",1);hdr[k.lower()]=v.strip()
                body=stream.read(int(hdr["content-length"]))
                assert int(hdr["seq"])==seq and hdr["sid"]==headers["SID"]
                conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                return ET.fromstring(ET.fromstring(body).findtext(".//LastChange")).find(".//{*}TransportState").get("val")
        assert event(0)=="NO_MEDIA_PRESENT"
        soap("SetAVTransportURI","<CurrentURI>http://192.0.2.1/music.mp3</CurrentURI><CurrentURIMetaData/>")
        soap("Play","<Speed>1</Speed>")
        state=event(1)
        if state=="STOPPED": state=event(2)
        assert state=="PLAYING"
        assert http("SUBSCRIBE",path,headers={"SID":headers["SID"],"TIMEOUT":"Second-30"})[0]==200
        soap("Seek","<Unit>REL_TIME</Unit><Target>0:00:09</Target>")
        assert soap("GetPositionInfo").findtext(".//RelTime")=="0:00:09"
        soap("Pause"); soap("Stop")
        assert http("UNSUBSCRIBE",path,headers={"SID":headers["SID"]})[0]==200

if __name__ == "__main__":
    with subprocess.Popen([sys.argv[1]],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True) as host:
        try:
            verify(int(host.stdout.readline()))
        finally:
            host.stdin.close()
            assert host.wait(timeout=5)==0, "Host failed during shutdown"
