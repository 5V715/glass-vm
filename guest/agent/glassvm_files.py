#!/usr/bin/env python3
"""Shows the phone folder picked in the app at /home/glass/Android.

Runs as root, as a FUSE file system. The app connects to port 7002 and answers one request at a
time, see app/src/main/java/dev/silas/glassvm/files/FileServer.kt. Without the app the folder is
empty and refuses changes.
"""
import errno
import os
import socket
import stat
import struct
import sys
import threading
import time

import glassvm_agent as agent

FILES_PORT = 7002
FILE_REQUEST, FILE_REPLY = 19, 20
STAT, LIST, READ, WRITE, CREATE, MKDIR, DELETE, RENAME, TRUNCATE = range(1, 10)
MOUNT = "/home/glass/Android"
ANSWER_TIMEOUT = 30
CACHE_SECONDS = 2
INFO = struct.Struct(">BQQ")  # is a folder, size, modified in milliseconds


def log(message):
    print(f"glassvm-files: {message}", file=sys.stderr, flush=True)


class PhoneError(OSError):
    pass


def request(op, path, offset=0, size=0, to="", data=b""):
    p, t = path.encode(), to.encode()
    return struct.pack(">BH", op, len(p)) + p + struct.pack(">QIH", offset, size, len(t)) + t + data


def parse_info(buffer, at):
    directory, size, modified = INFO.unpack_from(buffer, at)
    return {"dir": bool(directory), "size": size, "mtime": modified / 1000}, at + INFO.size


def parse_list(buffer):
    count, = struct.unpack_from(">I", buffer)
    at, entries = 4, {}
    for _ in range(count):
        length, = struct.unpack_from(">H", buffer, at)
        name = buffer[at + 2:at + 2 + length].decode("utf-8", "surrogateescape")
        entries[name], at = parse_info(buffer, at + 2 + length)
    return entries


class Phone:
    """The current connection to the app. A new one replaces the old one."""

    def __init__(self):
        self.lock = threading.Lock()
        self.sock = None
        self.cache = {}  # path: (time, info), filled by listings so "ls -l" needs one request

    def attach(self, sock):
        with self.lock:
            if self.sock:
                self.sock.close()
            sock.settimeout(ANSWER_TIMEOUT)
            self.sock = sock
            self.cache.clear()
        log("the phone is connected")

    @property
    def connected(self):
        return self.sock is not None

    def ask(self, op, path, **fields):
        with self.lock:
            if self.sock is None:
                raise PhoneError(errno.ENOTCONN, "the phone is not connected")
            try:
                agent.write_msg(self.sock, FILE_REQUEST, request(op, path, **fields))
                kind, answer = agent.read_msg(self.sock)
                if kind != FILE_REPLY or not answer:
                    raise ConnectionError(f"unexpected answer {kind}")
            except (OSError, ValueError) as error:
                log(f"the phone is gone: {error}")
                self.sock.close()
                self.sock = None
                raise PhoneError(errno.EIO, "the phone did not answer") from error
            if op not in (STAT, LIST, READ):
                self.cache.clear()
        if answer[0]:
            raise PhoneError(answer[0], os.strerror(answer[0]))
        return answer[1:]

    def stat(self, path):
        cached = self.cache.get(path)
        if cached and time.monotonic() - cached[0] < CACHE_SECONDS:
            return cached[1]
        return parse_info(self.ask(STAT, path), 0)[0]

    def list(self, path):
        entries = parse_list(self.ask(LIST, path))
        now, prefix = time.monotonic(), path.rstrip("/")
        for name, info in entries.items():
            self.cache[f"{prefix}/{name}"] = (now, info)
        return entries


def serve(phone, tcp):
    try:
        server = agent.listen(FILES_PORT, tcp)
    except OSError as error:
        log(f"can't wait for the phone: {error}")
        raise
    log(f"waiting for the phone on port {FILES_PORT}")
    while True:
        client, address = server.accept()
        if not tcp and address[0] != agent.HOST_CID:
            client.close()
            continue
        log(f"connection from {address}")
        phone.attach(client)


def operations(phone, uid, gid):
    try:
        import fusepy as fuse  # Debian's python3-fusepy, only in the image
    except ImportError:
        import fuse  # the same from pip

    class Files(fuse.Operations):
        def __call__(self, op, *args):
            try:
                return super().__call__(op, *args)
            except PhoneError as error:
                raise fuse.FuseOSError(error.errno) from None

        def getattr(self, path, fh=None):
            if path == "/" and not phone.connected:
                info = {"dir": True, "size": 0, "mtime": time.time()}
            else:
                info = phone.stat(path)
            mode = stat.S_IFDIR | 0o755 if info["dir"] else stat.S_IFREG | 0o644
            return {"st_mode": mode, "st_nlink": 2 if info["dir"] else 1, "st_size": info["size"],
                    "st_uid": uid, "st_gid": gid, "st_mtime": info["mtime"], "st_atime": info["mtime"],
                    "st_ctime": info["mtime"], "st_blocks": (info["size"] + 511) // 512}

        def readdir(self, path, fh):
            names = list(phone.list(path)) if phone.connected or path != "/" else []
            return [".", ".."] + names

        def read(self, path, size, offset, fh):
            return phone.ask(READ, path, offset=offset, size=size)

        def write(self, path, data, offset, fh):
            phone.ask(WRITE, path, offset=offset, data=bytes(data))
            return len(data)

        def create(self, path, mode, fi=None):
            phone.ask(CREATE, path)
            return 0

        def mkdir(self, path, mode):
            phone.ask(MKDIR, path)

        def unlink(self, path):
            phone.ask(DELETE, path)

        def rmdir(self, path):
            phone.ask(DELETE, path)

        def rename(self, old, new):
            phone.ask(RENAME, old, to=new)

        def truncate(self, path, length, fh=None):
            phone.ask(TRUNCATE, path, offset=length)

        # Android keeps no owners or permissions. Copying tools set them anyway, so these succeed.
        def chmod(self, path, mode):
            return 0

        def chown(self, path, uid, gid):
            return 0

        def utimens(self, path, times=None):
            return 0

        def statfs(self, path):
            return {"f_bsize": 4096, "f_frsize": 4096, "f_blocks": 1 << 24, "f_bfree": 1 << 23,
                    "f_bavail": 1 << 23, "f_namemax": 255}

    return fuse, Files()


def main():
    tcp = agent.boot_params().get("listen") == "tcp"
    owner = os.stat(os.path.dirname(MOUNT))
    os.makedirs(MOUNT, exist_ok=True)
    os.chown(MOUNT, owner.st_uid, owner.st_gid)
    phone = Phone()
    threading.Thread(target=serve, args=(phone, tcp), daemon=True).start()
    fuse, files = operations(phone, owner.st_uid, owner.st_gid)
    log(f"ready at {MOUNT}")
    fuse.FUSE(files, MOUNT, foreground=True, allow_other=True, fsname="phone", subtype="glassvm",
              big_writes=True, max_write=1 << 20, max_read=1 << 20,
              auto_cache=True)  # files changed on the phone are read again


if __name__ == "__main__":
    main()
