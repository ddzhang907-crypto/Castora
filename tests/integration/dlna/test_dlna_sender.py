"""Loopback DLNA fixture: real SOAP, local file HTTP/Range, cancellation and CLI exit.

The fixture does not decode media. Android rendering remains a separate device test.
"""

from pathlib import Path
REPOSITORY_ROOT = Path(__file__).resolve().parents[3]

import argparse
import base64
import http.server
import json
import subprocess
import tempfile
import threading
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from xml.sax.saxutils import escape


SERVICES = {
    'AVTransport': ['SetAVTransportURI', 'Play', 'Pause', 'Stop', 'Seek', 'GetTransportInfo', 'GetPositionInfo', 'GetCurrentTransportActions'],
    'RenderingControl': ['GetVolume', 'SetVolume', 'GetMute', 'SetMute'],
    'ConnectionManager': ['GetProtocolInfo'],
}
SOAP = 'http://schemas.xmlsoap.org/soap/envelope/'


class Renderer(http.server.ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self):
        super().__init__(('127.0.0.1', 0), Handler)
        self.uri = ''
        self.transport = 'STOPPED'
        self.position = '0:00:00'
        self.actions = []
        self.metadata = ''
        self.original = b''
        self.errors = []
        self.checked_http = False
        self.image = False


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *_):
        pass

    def reply(self, body):
        data = body.encode('utf-8')
        self.send_response(200)
        self.send_header('Content-Type', 'text/xml; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == '/nested/device.xml':
            services = ''.join(f'<service><serviceType>urn:schemas-upnp-org:service:{name}:1</serviceType>'
                               f'<serviceId>urn:upnp-org:serviceId:{name}</serviceId><controlURL>../{name}/control</controlURL>'
                               f'<SCPDURL>../{name}/scpd.xml</SCPDURL></service>' for name in SERVICES)
            self.reply('<root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>'
                       '<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>'
                       '<friendlyName>Fixture 客厅</friendlyName><UDN>uuid:loopback-renderer</UDN>'
                       f'<serviceList>{services}</serviceList></device></root>')
        else:
            name = self.path.split('/')[1]
            actions = ''.join(f'<action><name>{action}</name></action>' for action in SERVICES[name])
            self.reply(f'<scpd xmlns="urn:schemas-upnp-org:service-1-0"><actionList>{actions}</actionList></scpd>')

    def verify_resource(self):
        s = self.server
        with urllib.request.urlopen(urllib.request.Request(s.uri, method='HEAD'), timeout=4) as response:
            assert response.status == 200 and int(response.headers['Content-Length']) == len(s.original)
            assert response.headers['Accept-Ranges'] == 'bytes'
            assert response.read() == b''
        with urllib.request.urlopen(urllib.request.Request(s.uri, headers={'Range': 'bytes=3-8'}), timeout=4) as response:
            assert response.status == 206 and response.read() == s.original[3:9]
            assert response.headers['Content-Range'] == f'bytes 3-8/{len(s.original)}'
        with urllib.request.urlopen(urllib.request.Request(s.uri, headers={'Range': 'bytes=-4'}), timeout=4) as response:
            assert response.status == 206 and response.read() == s.original[-4:]
        try:
            urllib.request.urlopen(urllib.request.Request(s.uri, headers={'Range': f'bytes={len(s.original)}-'}), timeout=4)
        except urllib.error.HTTPError as error:
            assert error.code == 416
        else:
            raise AssertionError('Out-of-range request succeeded')
        s.checked_http = True

    def do_POST(self):
        s = self.server
        try:
            document = ET.fromstring(self.rfile.read(int(self.headers['Content-Length'])))
            command = document.find(f'{{{SOAP}}}Body')[0]
            name = command.tag.split('}')[-1]
            args = {child.tag.split('}')[-1]: child.text or '' for child in command}
            s.actions.append(name)
            result = {}
            if name == 'SetAVTransportURI':
                s.uri = args['CurrentURI']
                s.metadata = args['CurrentURIMetaData']
                parsed = ET.fromstring(s.metadata)
                title = parsed.find('.//{http://purl.org/dc/elements/1.1/}title').text
                assert title == ('照片 & 中文.png' if s.image else '视频 & 中文.mp4')
            elif name == 'Play':
                self.verify_resource()
                s.transport = 'PLAYING'
            elif name == 'Pause':
                s.transport = 'PAUSED_PLAYBACK'
            elif name == 'Stop':
                s.transport = 'STOPPED'
            elif name == 'Seek':
                assert args['Unit'] == 'REL_TIME'
                s.position = args['Target']
            elif name == 'GetProtocolInfo':
                result = {'Source': '', 'Sink': 'http-get:*:video/mp4:*,http-get:*:image/png:*'}
            elif name == 'GetTransportInfo':
                result = {'CurrentTransportState': s.transport, 'CurrentTransportStatus': 'OK', 'CurrentSpeed': '1'}
            elif name == 'GetPositionInfo':
                result = {'TrackURI': s.uri, 'TrackDuration': '0:00:30', 'RelTime': s.position}
            elif name == 'GetCurrentTransportActions':
                result = {'Actions': 'Stop' if s.image else 'Play,Pause,Seek,Stop'}
            elif name == 'GetVolume':
                result = {'CurrentVolume': '70'}
            elif name == 'GetMute':
                result = {'CurrentMute': '0'}
            service = self.path.split('/')[1]
            body = ''.join(f'<{k}>{escape(v)}</{k}>' for k, v in result.items())
            self.reply(f'<s:Envelope xmlns:s="{SOAP}"><s:Body><u:{name}Response xmlns:u="urn:schemas-upnp-org:service:{service}:1">'
                       f'{body}</u:{name}Response></s:Body></s:Envelope>')
        except Exception as error:
            s.errors.append(repr(error))
            self.send_error(500)


def run(exe):
    with tempfile.TemporaryDirectory(prefix='xcast-dlna-') as directory:
        for image in (False, True):
            server = Renderer()
            server.image = image
            server.original = (base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aX1kAAAAASUVORK5CYII=')
                               if image else b'\x00\x00\x00\x18ftypisom\x00\x00\x00\x00isommp42' + bytes(range(256)) * 8)
            path = Path(directory) / ('照片 & 中文.png' if image else '视频 & 中文.mp4')
            path.write_bytes(server.original)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                command = [str(exe), '--dlna-cast', '--url', f'http://127.0.0.1:{server.server_port}/nested/device.xml',
                           '--source', '127.0.0.1', '--file', str(path), '--seconds', '3' if image else '7']
                if not image:
                    command += ['--pause', '--seek', '12']
                startup = subprocess.STARTUPINFO()
                startup.dwFlags |= subprocess.STARTF_USESHOWWINDOW
                result = subprocess.run(command, capture_output=True, encoding='utf-8', timeout=45, startupinfo=startup)
                assert not server.errors, server.errors
                assert result.returncode == 0, result.stdout + result.stderr
                assert server.checked_http
                assert 'SetAVTransportURI' in server.actions and 'Stop' in server.actions
                if not image:
                    assert 'Pause' in server.actions and 'Seek' in server.actions
                try:
                    urllib.request.urlopen(server.uri, timeout=2)
                except (OSError, urllib.error.URLError):
                    pass
                else:
                    raise AssertionError('Media URL survived sender exit')
                print(json.dumps({'kind': 'image' if image else 'video', 'soap': True, 'httpRange': True, 'revoked': True}))
            finally:
                server.shutdown()
                server.server_close()
                thread.join()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--exe', type=Path, required=True)
    run(parser.parse_args().exe.resolve())
