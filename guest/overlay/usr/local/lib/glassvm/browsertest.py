"""Finds out whether a browser draws correctly on this phone's GPU, used by glassvm-firefox and glassvm-chromium.

The browser draws a test page in every way it offers, without the GPU first. The way whose picture
matches that one best, and closely enough, is chosen. Results and small pictures go to the log,
because which GPU features fail can only be found out on the phone.
"""
import base64
import http.server
import json
import os
import pathlib
import signal
import struct
import subprocess
import tempfile
import threading
import time
import zlib

SOFTWARE = "software"
MAX_WRONG = 0.01
# Gradients, text, rounded corners, transparency and an image. Then small parts change one by one,
# because Firefox redraws only those.
PAGE = b"""<!DOCTYPE html><meta charset=utf-8><style>
*{box-sizing:border-box}body{margin:0;height:100vh;overflow:hidden;background:linear-gradient(90deg,#3060c0,#c06030);
font:5vh DejaVu Sans;color:#fff}h1{margin:3vh;font-size:12vh}div{position:absolute}
.card{left:5vw;top:30vh;width:40vw;height:40vh;border-radius:5vh;background:#fffc;color:#123;padding:4vh;box-shadow:0 2vh 5vh #0008}
.box{width:8vw;height:14vh;top:75vh;background:#222}canvas{position:absolute;right:5vw;top:30vh;width:40vw;height:40vh}
</style><h1>Glass VM</h1><div class=card>The quick brown fox jumps over the lazy dog. 0123456789</div><canvas width=64 height=64></canvas>
<script>const g=document.querySelector("canvas").getContext("2d");for(let y=0;y<64;y++)for(let x=0;x<64;x++){
g.fillStyle=`rgb(${x*4},${y*4},${(x^y)*4})`;g.fillRect(x,y,1,1)}
const boxes=[...Array(8).keys()].map(i=>{const b=document.createElement("div");b.className="box";b.style.left=4+i*11.5+"vw";
document.body.append(b);return b});let step=0;
function next(){if(step<8){boxes[step].style.background=`hsl(${step*45},90%,50%)`;boxes[step].textContent=step;step++;setTimeout(next,250)}
else setTimeout(()=>fetch("/done"),700)}addEventListener("load",()=>setTimeout(next,700))</script>"""


def end(process):
    for number in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(process.pid, number)
            process.wait(8)
        except (ProcessLookupError, subprocess.TimeoutExpired):
            continue


class Picture:
    def __init__(self):
        data = subprocess.run(["grim", "-t", "ppm", "-"], stdout=subprocess.PIPE, check=True, timeout=30).stdout
        _, width, height, _ = data[:40].split(maxsplit=4)[:4]
        self.width, self.height = int(width), int(height)
        self.pixels = data[-self.width * self.height * 3:]

    def wrong(self, other):
        """The share of pixels that look different. Looks at every third pixel in both directions."""
        if (self.width, self.height) != (other.width, other.height):
            return 1.0
        row, bad, count = self.width * 3, 0, 0
        for y in range(0, self.height, 3):
            a, b = self.pixels[y * row:(y + 1) * row], other.pixels[y * row:(y + 1) * row]
            count += (self.width + 2) // 3
            if a != b:
                bad += sum(abs(a[x] - b[x]) > 40 or abs(a[x + 1] - b[x + 1]) > 40 or abs(a[x + 2] - b[x + 2]) > 40
                           for x in range(0, row, 9))
        return bad / count

    def log(self, name, width=400):
        """Prints a small PNG. The log cuts long lines."""
        step = max(1, self.width // width)
        rows = b""
        for y in range(0, self.height - step + 1, step):
            row = self.pixels[y * self.width * 3:(y + 1) * self.width * 3]
            rows += b"\0" + b"".join(row[x:x + 3] for x in range(0, self.width * 3 - step * 3 + 1, step * 3))
        width, height = (self.width - step) // step + 1, (self.height - step) // step + 1

        def chunk(kind, data):
            return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

        png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
               + chunk(b"IDAT", zlib.compress(rows, 9)) + chunk(b"IEND", b""))
        text = base64.b64encode(png).decode()
        for i in range(0, len(text), 360):
            print(f"png {name} {i // 360} {text[i:i + 360]}", flush=True)
            time.sleep(0.01)




class Browser:
    """What differs between browsers. Ways map a name to settings; the first one is without the GPU."""
    name = ""
    picture_prefix = ""
    ways = {}
    trace = None  # way and program name for recording the Vulkan calls when no way works

    def start(self, way, profile, url, **more):
        raise NotImplementedError

    def check(self):
        """Says what the browser does not know of the settings."""

    def say(self, *text):
        print(f"glassvm: {self.name} test:", *text, flush=True)

    @property
    def state_path(self):
        mode = os.environ.get("GLASSVM_GPU_MODE", SOFTWARE)
        return pathlib.Path.home() / ".cache/glassvm" / f"{self.name.lower()}-{mode}.json"

    def load(self):
        try:
            return json.loads(self.state_path.read_text())
        except (OSError, ValueError):
            return {"tried": {}}

    def save(self, state):
        """On the disk before the next way is tried, because that one may take the VM down."""
        self.state_path.parent.mkdir(parents=True, exist_ok=True)
        with open(self.state_path, "w") as file:
            json.dump(state, file)
            file.flush()
            os.fsync(file.fileno())

    # The way to use before a test has chosen one, with a GPU mode. The tests run only when asked.
    untested = SOFTWARE

    def chosen(self):
        default = self.untested if os.environ.get("GLASSVM_GPU_MODE") else SOFTWARE
        return self.load().get("chosen", default)

    def draw(self, way, url, done, limit, **more):
        """Returns the finished page, or None if the browser did not get that far, and what it showed."""
        done.clear()
        with tempfile.TemporaryDirectory(prefix=f"{self.name.lower()}-test-", ignore_cleanup_errors=True) as profile:
            process = self.start(way, profile, url, **more)
            try:
                finished = done.wait(limit)
                time.sleep(0.5)
                picture = Picture()
                return picture if finished else None, picture
            finally:
                end(process)

    def test(self, big_pictures=("gpu",)):
        state = self.load()
        if "chosen" in state:
            return
        done = threading.Event()

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path == "/done":
                    done.set()
                self.send_response(200)
                self.send_header("Content-Type", "text/html")
                self.end_headers()
                self.wfile.write(PAGE if self.path == "/" else b"")

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        url = f"http://127.0.0.1:{server.server_port}/"
        self.say("starts, this takes about two minutes")
        self.check()
        # Rarely a browser opens a window and then does nothing.
        for attempt in range(3):
            begin = time.time()
            reference, picture = self.draw(SOFTWARE, url, done, 60 * 2 ** attempt)
            if reference is not None:
                break
            self.say(f"no page without the GPU, attempt {attempt + 1}")
        if reference is None:
            self.say("the page did not finish even without the GPU")
            picture.log(self.picture_prefix + SOFTWARE)
            return
        limit = max(15, 3 * (time.time() - begin))
        reference.log(self.picture_prefix + SOFTWARE)
        for way in self.ways:
            if way == SOFTWARE or way in state["tried"]:
                continue
            state["tried"][way] = "did not end"
            self.save(state)
            try:
                finished, picture = self.draw(way, url, done, limit)
                wrong = picture.wrong(reference)
                self.say(f"{way}: {wrong:.2%} wrong{'' if finished else ', did not finish'}")
                state["tried"][way] = wrong if finished else 1.0
                picture.log(self.picture_prefix + way, 400 if way in big_pictures else 240)
            except (OSError, subprocess.SubprocessError, ValueError) as error:
                self.say(f"{way}: {error!r}")
                state["tried"][way] = 1.0
            self.save(state)
        good = [way for way in self.ways if isinstance(state["tried"].get(way), float) and state["tried"][way] <= MAX_WRONG]
        if not good and self.trace:
            way, program = self.trace
            self.say("records how it uses the GPU")
            self.draw(way, url, done, limit, GLASSVM_VK_TRACE=program, GLASSVM_VK_TRACE_LINES="2500")
        state["chosen"] = good[0] if good else SOFTWARE
        self.save(state)
        self.say("chosen:", state["chosen"])
