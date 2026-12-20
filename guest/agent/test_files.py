import errno
import os
import socket
import tempfile
import threading
import unittest

import fake_phone
import glassvm_files as files


class PhoneTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.TemporaryDirectory()
        self.addCleanup(self.root.cleanup)
        guest, app = socket.socketpair()
        self.addCleanup(app.close)
        threading.Thread(target=fake_phone.serve, args=(app, self.root.name), daemon=True).start()
        self.phone = files.Phone()
        self.phone.attach(guest)

    def test_request_layout_matches_the_app(self):
        # The same bytes FileServerTest in the app decodes.
        self.assertEqual(files.request(files.RENAME, "/a", to="/b"),
                         bytes([8, 0, 2]) + b"/a" + bytes(8) + bytes(4) + bytes([0, 2]) + b"/b")

    def test_writes_and_reads(self):
        self.phone.ask(files.CREATE, "/a.txt")
        self.phone.ask(files.WRITE, "/a.txt", offset=0, data="Grüße".encode())
        with open(os.path.join(self.root.name, "a.txt"), encoding="utf-8") as f:
            self.assertEqual(f.read(), "Grüße")
        self.assertEqual(self.phone.ask(files.READ, "/a.txt", offset=1, size=100), "Grüße".encode()[1:])

    def test_lists_and_caches(self):
        self.phone.ask(files.MKDIR, "/dir")
        self.phone.ask(files.CREATE, "/dir/x")
        self.phone.ask(files.WRITE, "/dir/x", data=b"12345")
        entries = self.phone.list("/dir")
        self.assertEqual(entries["x"]["size"], 5)
        self.assertFalse(entries["x"]["dir"])
        self.assertIn("/dir/x", self.phone.cache)
        self.assertTrue(self.phone.stat("/dir")["dir"])

    def test_changes_forget_the_cache(self):
        self.phone.ask(files.CREATE, "/x")
        self.phone.list("/")
        self.phone.ask(files.WRITE, "/x", data=b"abc")
        self.assertEqual(self.phone.stat("/x")["size"], 3)

    def test_errors_carry_the_number(self):
        with self.assertRaises(files.PhoneError) as caught:
            self.phone.stat("/missing")
        self.assertEqual(caught.exception.errno, errno.ENOENT)

    def test_lost_phone(self):
        self.phone.sock.close()
        with self.assertRaises(files.PhoneError) as caught:
            self.phone.stat("/")
        self.assertEqual(caught.exception.errno, errno.EIO)
        with self.assertRaises(files.PhoneError) as caught:
            self.phone.stat("/")
        self.assertEqual(caught.exception.errno, errno.ENOTCONN)


if __name__ == "__main__":
    unittest.main()
