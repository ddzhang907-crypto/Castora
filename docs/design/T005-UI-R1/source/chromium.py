"""Local Chromium capture utility shared with the T002 visual study."""
import base64
import io
import json
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path
from urllib.request import urlopen

from PIL import Image
from websocket import create_connection

class Browser:
    def __init__(self, profile):
        candidates = [os.environ.get("CASTORA_CHROME"), shutil.which("chromium"),
                      shutil.which("google-chrome"), shutil.which("chrome"),
                      r"C:\Program Files\Google\Chrome\Application\chrome.exe",
                      r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"]
        executable = next(Path(p) for p in candidates if p and Path(p).is_file())
        self.process = subprocess.Popen(
            [str(executable), "--headless=new", "--hide-scrollbars", "--no-first-run",
             "--no-default-browser-check", "--disable-background-networking",
             "--remote-debugging-port=0", "--remote-allow-origins=http://127.0.0.1",
             "--user-data-dir=" + str(profile), "about:blank"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.seq = 0
        self.socket = None
        try:
            port_file = profile / "DevToolsActivePort"
            for _ in range(200):
                if port_file.is_file() and port_file.stat().st_size > 3:
                    break
                time.sleep(.1)
            port = port_file.read_text().splitlines()[0]
            with urlopen("http://127.0.0.1:" + port + "/json/list", timeout=10) as response:
                tab = next(t for t in json.load(response) if t["type"] == "page")
            self.socket = create_connection(tab["webSocketDebuggerUrl"], timeout=45,
                                            origin="http://127.0.0.1")
            self.call("Page.enable")
        except BaseException:
            self.close()
            raise

    def close(self):
        if self.socket:
            self.socket.close()
        self.process.terminate()
        self.process.wait(timeout=15)

    def call(self, method, **params):
        self.seq += 1
        self.socket.send(json.dumps({"id": self.seq, "method": method, "params": params}))
        while True:
            reply = json.loads(self.socket.recv())
            if reply.get("id") == self.seq:
                if "error" in reply:
                    raise RuntimeError(reply["error"])
                return reply["result"]

    def js(self, expression):
        result = self.call("Runtime.evaluate", expression=expression,
                           awaitPromise=True, returnByValue=True)
        if "exceptionDetails" in result:
            raise RuntimeError(result["exceptionDetails"])
        return result["result"].get("value")

    def show(self, url, width, height, density=1):
        self.call("Emulation.setDeviceMetricsOverride", width=width, height=height,
                  deviceScaleFactor=density, mobile=False)
        self.call("Page.navigate", url=url)
        for _ in range(150):
            if self.js("location.href === " + json.dumps(url) + " && document.readyState === 'complete'"):
                break
            time.sleep(.05)
        else:
            raise RuntimeError("Navigation timed out: " + url)
        self.js("""(async () => {
          await document.fonts.ready;
          await Promise.all(Array.from(document.images, i => i.decode()));
          await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)));
          return true;
        })()""")

    def capture(self, filename, expected):
        data = base64.b64decode(self.call("Page.captureScreenshot", format="png",
                                         fromSurface=True, captureBeyondViewport=False)["data"])
        with Image.open(io.BytesIO(data)) as img:
            assert img.size == expected, (filename, img.size, expected)
        filename.write_bytes(data)

