"""Answers the guest's file requests from a local folder, like the app does with the phone's.

For tests only. The app's version is app/src/main/java/dev/silas/glassvm/files/FileServer.kt.
"""
import errno
import os
import struct

import glassvm_agent as agent
import glassvm_files as files


def info(path):
    s = os.stat(path)
    directory = os.path.isdir(path)
    return files.INFO.pack(directory, 0 if directory else s.st_size, int(s.st_mtime * 1000))


def answer(root, payload):
    op, length = struct.unpack_from(">BH", payload)
    path = payload[3:3 + length].decode()
    offset, size, to_length = struct.unpack_from(">QIH", payload, 3 + length)
    at = 3 + length + 14
    to = payload[at:at + to_length].decode()
    data = payload[at + to_length:]
    if ".." in path.split("/") + to.split("/"):
        return bytes([errno.EACCES])
    real = os.path.join(root, path.lstrip("/"))
    try:
        if op == files.STAT:
            return b"\0" + info(real)
        if op == files.LIST:
            names = sorted(os.listdir(real))
            out = bytearray(b"\0" + struct.pack(">I", len(names)))
            for name in names:
                out += struct.pack(">H", len(name.encode())) + name.encode() + info(os.path.join(real, name))
            return bytes(out)
        if op == files.READ:
            with open(real, "rb") as f:
                f.seek(offset)
                return b"\0" + f.read(size)
        if op == files.WRITE:
            with open(real, "r+b") as f:
                f.seek(offset)
                f.write(data)
        elif op == files.CREATE:
            os.close(os.open(real, os.O_CREAT | os.O_EXCL | os.O_WRONLY))
        elif op == files.MKDIR:
            os.mkdir(real)
        elif op == files.DELETE:
            (os.rmdir if os.path.isdir(real) else os.unlink)(real)
        elif op == files.RENAME:
            os.replace(real, os.path.join(root, to.lstrip("/")))
        elif op == files.TRUNCATE:
            os.truncate(real, offset)
        else:
            return bytes([errno.EINVAL])
        return b"\0"
    except OSError as error:
        return bytes([error.errno or errno.EIO])


def serve(sock, root):
    """Answers until the guest closes the connection."""
    while True:
        try:
            kind, payload = agent.read_msg(sock)
        except ConnectionError:
            return
        assert kind == files.FILE_REQUEST, kind
        print("fake phone: request", payload[:1].hex(), payload[3:3 + payload[2]].decode(errors="replace"), flush=True)
        agent.write_msg(sock, files.FILE_REPLY, answer(root, payload))
