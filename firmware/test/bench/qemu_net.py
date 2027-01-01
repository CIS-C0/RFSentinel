#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""The whole board firmware in QEMU, alone with its WiFi: joins, and sends over its own TCP and TLS to a broker on this
computer that also fails in the ways brokers do. Shows each visit's memory. Run by: bench.py net
"""
import asyncio
import datetime
import os
import random
import re
import shutil
import socket
import ssl
import struct
import sys
import threading
import time

from meshtastic.protobuf import admin_pb2
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

from qemu_ble import CONFIG, Board, World, big_setup, until


def certificates(work):
    """A chain of three, as public brokers send: the board keeps all of it in memory during the handshake."""
    now, above, chain = datetime.datetime.now(datetime.timezone.utc), None, []
    for name in ("Bench Root", "Bench Middle", "broker.test"):
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        who = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
        signer, by = above or (key, who)
        chain.insert(0, x509.CertificateBuilder().subject_name(who).issuer_name(by).public_key(key.public_key()).serial_number(x509.random_serial_number())
                     .not_valid_before(now - datetime.timedelta(1)).not_valid_after(now + datetime.timedelta(99))
                     .add_extension(x509.BasicConstraints(ca=name != "broker.test", path_length=None), True).sign(signer, hashes.SHA256()))
        above = key, who
    path = os.path.join(work, "broker.pem")
    with open(path, "wb") as f:
        f.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        f.write(b"".join(c.public_bytes(serialization.Encoding.PEM) for c in chain))
    return path


class Broker:
    """MQTT as far as the board uses it. [mode]: ok, closes, silent, slow, cuts (after the first packet)."""

    def __init__(self, work, plain=False):
        self.plain = plain
        self.mode, self.packets, self.sessions, self.said = "ok", [], 0, []
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.maximum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(certificates(work))
        self.server = socket.create_server(("127.0.0.1", 0), backlog=20)
        self.port = self.server.getsockname()[1]
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            threading.Thread(target=self.talk, args=(self.server.accept()[0], self.mode), daemon=True).start()

    def talk(self, c, mode):
        try:
            c.settimeout(30)
            if mode == "closes":
                return c.close()
            if mode == "silent":
                return time.sleep(20)
            if mode == "slow":
                time.sleep(4)
            if not self.plain:
                c = self.tls.wrap_socket(c, server_side=True)
            read = c.makefile("rb")
            while head := read.read(1):
                n = shift = 0
                while (b := read.read(1)[0]) & 128:
                    n |= (b & 127) << shift
                    shift += 7
                body = read.read(n | b << shift)
                if head[0] == 0x10:
                    c.sendall(b"\x20\2\0\0")
                elif head[0] >> 4 == 3:
                    at = 2 + struct.unpack(">H", body[:2])[0]
                    self.packets.append((time.time(), body[at:]))
                    if mode == "cuts":
                        return c.close()
                elif head[0] == 0xC0:
                    c.sendall(b"\xd0\0")
                elif head[0] == 0xE0:
                    self.sessions += 1
                    break
        except Exception as e:
            self.said.append(f"{type(e).__name__} {e}"[:100])
        finally:
            c.close()


def net_setup(port, tls, every=1):
    def text(s):
        return bytes([len(s)]) + s
    return b"\1\1" + text(b"emu-net") + text(b"password") + bytes([tls]) + text(b"10.0.2.2") + struct.pack("<H", port) + text(b"") + text(b"") + bytes(range(8)) + bytes([every])


async def scenario(image, work, minutes, memory, how):
    plain, saving = "plain" in how, "saving" in how
    results = []

    def check(name, ok, seen=""):
        results.append(ok)
        print(f"{'PASS' if ok else 'FAIL'}  {name}{'  [' + str(seen) + ']' if seen != '' else ''}", flush=True)

    flash = os.path.join(work, "net-flash.bin")
    shutil.copy(image, flash)
    size = 1 << 20 << (open(image, "rb").read(0x10004)[-1] >> 4)
    with open(flash, "r+b") as f:
        f.seek(0, 2)
        f.write(b"\xff" * (size - f.tell()))
    broker = Broker(work, plain)
    board = Board(flash, 5581, more=["-nic", "user,model=open_eth"] + (["-m", memory] if memory else []))
    world = World(board)
    world.make_phone()
    await world.phone.power_on()
    crowd = asyncio.create_task(world.crowd())

    async def phone(setup=False, stay=3.0):
        await world.connect(120)
        await world.subscribe()
        await world.command(CONFIG + struct.pack("<I", int(time.time())))
        if setup:
            await world.setup(big_setup(6000))
            await world.command(b"\x08" + net_setup(broker.port, not plain))
        await asyncio.sleep(stay)
        said = await world.info()
        await (world.vanish() if random.random() < 0.5 else world.conn.disconnect())
        return said

    def visits():
        return re.findall(r"RFSentinel: over WiFi: (\w+)", board.text())

    try:
        board.start()
        await world.attach()
        print("     ", await phone(True), flush=True)
        if saving:
            await world.connect(120)
            a = admin_pb2.AdminMessage()
            cfg = await world.mesh_config()
            a.set_config.power.CopyFrom(next(m.config.power for m in cfg if m.HasField("config") and m.config.HasField("power")))
            a.set_config.power.is_power_saving = True
            screen = admin_pb2.AdminMessage()  # asleep 70 s after the last word, not 11 minutes
            screen.set_config.display.CopyFrom(next(m.config.display for m in cfg if m.HasField("config") and m.config.HasField("display")))
            screen.set_config.display.screen_on_secs = 10
            starts = board.starts()
            me = next(m.my_info.my_node_num for m in cfg if m.HasField("my_info"))
            try:
                for msg in (admin_pb2.AdminMessage(begin_edit_settings=True), screen, a, admin_pb2.AdminMessage(commit_edit_settings=True)):  # one restart
                    await world.admin(me, msg)
            except Exception as e:
                print("      power saving write ended with", type(e).__name__)
            print("      power saving on, restarted:", await until(lambda: board.starts() > starts, 60), flush=True)
            await world.detach()
            await world.attach()
        check("alone: the broker gets packets", await until(lambda: broker.packets, 150), f"{visits()} {broker.said[-2:]}")
        calm = time.time() + minutes * 20
        await until(lambda: time.time() > calm, 9999, 1)
        calm = visits()  # without PSRAM it gives up room until a visit fits, twice at most (160, 80, 40 devices)
        check("nothing wrong: each visit works", set(calm) <= {"ok", "nomemory"} and calm[-1:] == ["ok"] and calm.count("nomemory") < (1 if memory else 3), calm)
        end, worst = time.time() + minutes * 40, 0
        while time.time() < end:
            n, starts = len(broker.packets), board.starts()
            what = random.choice(["closes", "silent", "slow", "cuts", "phone", "phone", "link"])
            if what == "phone":
                try:
                    await phone(stay=random.random() * 8)
                except Exception as e:
                    print("      phone:", world.at, type(e).__name__, str(e)[:80], flush=True)
            elif what == "link":
                def monitor(line):
                    with socket.create_connection(("127.0.0.1", board.port + 100), 5) as s:
                        s.sendall(line)
                        time.sleep(0.3)
                nic = b"open_eth.0"
                monitor(b"set_link " + nic + b" off\n")
                await asyncio.sleep(20)
                monitor(b"set_link " + nic + b" on\n")
            else:
                broker.mode = what
                await asyncio.sleep(25)
                broker.mode = "ok"
            at, n = time.time(), len(broker.packets)
            back = await until(lambda: len(broker.packets) > n, 400)
            worst = max(worst, time.time() - at)
            print(f"      {what}: packets again after {time.time() - at:.0f} s, {board.starts() - starts} restarts, visits {visits()[-5:]}", flush=True)
            if not back or board.crashes():
                break
        check("after every trouble packets arrive again within 5 minutes", worst < 300, f"longest {worst:.0f} s")
        check("listens again after each visit", "WiFi could not start" not in board.text())
        check("never asleep", "EMU asleep" not in board.text())
        check("no crash", not board.crashes(), board.crashes()[:3])
    except Exception:
        print("board log:\n" + board.text()[-6000:], flush=True)
        raise
    finally:
        crowd.cancel()
        seen = re.findall(r"EMU visit (\d+) largest (\d+)", board.text())
        print("memory at each visit, free/largest piece:", " ".join(f"{int(a) // 1000}/{int(b) // 1000}" for a, b in seen), flush=True)
        print("lowest ever:", min([int(x) for x in re.findall(r"EMU heap \d+ lowest (\d+)", board.text())] or [0]), "starts:", board.starts(), "sessions:", broker.sessions,
              "packets:", len(broker.packets), "visits:", {w: visits().count(w) for w in set(visits())}, "broker:", broker.said[-4:], flush=True)
        await world.detach()
        board.cut()
    return results.count(False)


if __name__ == "__main__":
    random.seed(2)
    sys.exit(1 if asyncio.run(scenario(sys.argv[1], sys.argv[2], float(sys.argv[3]), sys.argv[4], sys.argv[5:])) else 0)
