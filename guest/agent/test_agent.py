import json
import os
import shutil
import socket
import struct
import subprocess
import threading
import time
import unittest

import glassvm_agent as agent


class FakeDevice:
    def __init__(self):
        self.events = []

    def emit(self, events):
        self.events += events


def ffmpeg_stream(frames=20):
    return ["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=30",
            "-frames:v", str(frames), "-c:v", "libx264", "-pix_fmt", "yuv420p",
            "-preset", "ultrafast", "-tune", "zerolatency", "-f", "flv", "pipe:1"]


def wait_until(condition, timeout=5):
    end = time.time() + timeout
    while not condition() and time.time() < end:
        time.sleep(0.01)
    return condition()


class WireTest(unittest.TestCase):
    def test_round_trip_and_size_limit(self):
        a, b = socket.socketpair()
        with a, b:
            agent.write_msg(a, agent.TEXT, "Grüße".encode())
            self.assertEqual((agent.TEXT, "Grüße".encode()), agent.read_msg(b))
            a.sendall(struct.pack(">BI", 1, agent.MAX_MESSAGE + 1))
            with self.assertRaises(ConnectionError):
                agent.read_msg(b)


@unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg")
class VideoTest(unittest.TestCase):
    def test_real_stream_in_odd_chunks_decodes(self):
        data = subprocess.check_output(ffmpeg_stream())
        demuxer, messages = agent.FlvDemuxer(), []
        for start in range(0, len(data), 977):
            messages += demuxer.feed(data[start:start + 977])
        kinds = [kind for kind, _ in messages]
        self.assertEqual([agent.CONFIG] + [agent.FRAME] * 20, kinds)
        key, pts = struct.unpack(">BQ", messages[1][1][:9])
        self.assertEqual((1, 0), (key, pts))
        stream = messages[0][1] + b"".join(m[9:] for k, m in messages if k == agent.FRAME)
        raw = subprocess.run(["ffmpeg", "-v", "error", "-f", "h264", "-i", "pipe:0", "-f", "rawvideo",
                              "-pix_fmt", "gray", "pipe:1"], input=stream, capture_output=True, check=True)
        self.assertEqual(b"", raw.stderr)
        self.assertEqual(20 * 320 * 240, len(raw.stdout))

    def start(self, width, height, fps):
        # An endless real-time encoder, like the desktop.
        command = ffmpeg_stream(100000)
        command.insert(3, "-re")
        process = subprocess.Popen(command, stdout=subprocess.PIPE)
        self.processes.append(process)
        return process, os.dup(process.stdout.fileno())

    def connect(self, server):
        ours, theirs = socket.socketpair()
        self.addCleanup(ours.close)
        threading.Thread(target=agent.run_client, args=(theirs, server.serve), daemon=True).start()
        agent.write_msg(ours, agent.START, struct.pack(">HHH", 1920, 1080, 60))
        return ours

    def test_second_client_replaces_first(self):
        self.processes = []
        server = agent.VideoServer(start=self.start)
        first = self.connect(server)
        self.assertEqual(agent.CONFIG, agent.read_msg(first)[0])
        second = self.connect(server)
        self.assertEqual(agent.CONFIG, agent.read_msg(second)[0])
        self.assertTrue(wait_until(lambda: self.processes[0].poll() is not None))
        for _ in range(5):
            self.assertEqual(agent.FRAME, agent.read_msg(second)[0])
        second.close()
        self.assertTrue(wait_until(lambda: self.processes[1].poll() is not None))
        for process in self.processes:
            process.stdout.close()

    def test_bad_mode_is_reported(self):
        ours, theirs = socket.socketpair()
        with ours, theirs:
            agent.write_msg(ours, agent.START, struct.pack(">HHH", 1921, 1080, 60))
            agent.VideoServer(start=self.fail).serve(theirs)
            self.assertEqual(agent.ERROR, agent.read_msg(ours)[0])


class ControlTest(unittest.TestCase):
    def test_hello_input_text_and_release_on_disconnect(self):
        device, typed, off = FakeDevice(), [], []
        session = agent.ControlSession(device, typed.append, lambda: off.append(1), {"renderer": "x"})
        ours, theirs = socket.socketpair()
        thread = threading.Thread(target=agent.run_client, args=(theirs, session.serve))
        thread.start()
        kind, hello = agent.read_msg(ours)
        self.assertEqual((agent.HELLO, {"renderer": "x"}), (kind, json.loads(hello)))
        agent.write_msg(ours, agent.INPUT, struct.pack(">HHiHHi", 1, 29, 1, 2, 0, -5))
        agent.write_msg(ours, agent.TEXT, "ä€".encode())
        agent.write_msg(ours, agent.SHUTDOWN)
        ours.close()
        thread.join(5)
        self.assertEqual([(1, 29, 1), (2, 0, -5), (1, 29, 0)], device.events)
        self.assertEqual((["ä€"], [1]), (typed, off))

    def test_renderer_classification(self):
        for name in ("virgl (Mali-G715)", "zink Vulkan 1.3(Virtio-GPU GFXStream (Mali-G715))"):
            self.assertTrue(agent.classify_renderer(name), name)
        for name in ("llvmpipe (LLVM 19)", "virgl (LLVMPIPE (LLVM 19))", "zink Vulkan 1.4(llvmpipe)", "unknown", ""):
            self.assertFalse(agent.classify_renderer(name), name)


if __name__ == "__main__":
    unittest.main()
