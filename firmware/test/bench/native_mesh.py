#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Several boards as Meshtastic's own Linux build with the module, joined over a simulated LoRa channel; the phone is
Meshtastic's own Python client. Run by: bench.py native
"""
import os
import re
import shutil
import signal
import struct
import subprocess
import sys
import threading
import time

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from meshtastic import tcp_interface
from meshtastic.protobuf import admin_pb2, mesh_pb2, portnums_pb2
from pubsub import pub

SETUP = (b"\1\1" + b"k" * 32 + b"GRP1" + b"c" * 32 + b"\5Board" + b"\1\6CAMERA" + b"\1\0" + b"\2\x50\0\6camera\4Name" + b"\2\1\1")
results = []


def check(name, ok, seen=""):
    results.append(bool(ok))
    print(f"{'PASS' if ok else 'FAIL'}  {name}{'  [' + str(seen) + ']' if seen != '' else ''}", flush=True)


class Phone(tcp_interface.TCPInterface):
    """Meshtastic's client, plus the relay frames (0x94 0xc5) that it doesn't know, taken from the same stream."""

    def __init__(self, port):
        self.records, self.raw, self.keep = [], b"", b""
        super().__init__("127.0.0.1", portNumber=port, noNodes=False)

    def _readBytes(self, length):
        b = super()._readBytes(length)
        if b:
            self.raw += b
            while True:
                at = self.raw.find(b"\x94\xc5")
                if at < 0:
                    self.raw = self.raw[-1:]
                    break
                if len(self.raw) < at + 4:
                    break
                n = struct.unpack_from(">H", self.raw, at + 2)[0]
                if n > 512:
                    self.raw = self.raw[at + 1:]
                    continue
                if len(self.raw) < at + 4 + n:
                    break
                p, body = 0, self.raw[at + 4:at + 4 + n]
                while p + 3 <= n:
                    k = 3 + struct.unpack_from("<H", body, p + 1)[0]
                    self.records.append(body[p:p + k])
                    p += k
                self.raw = self.raw[at + 4 + n:]
        return b

    def command(self, b):
        self._writeBytes(b"\x94\xc5" + struct.pack(">H", len(b)) + b)

    def info(self):
        self.records.clear()
        self.command(b"\4")
        for _ in range(60):
            for r in self.records:
                if r[0] == 5:
                    return r[3:].decode()
            time.sleep(0.05)
        return ""

    def setup(self, blob):
        for off in range(0, len(blob), 400):
            self.command(struct.pack("<BHH", 5, off, len(blob)) + blob[off:off + 400])


class Node:
    def __init__(self, exe, work, n, air, first=0):
        self.exe, self.n, self.air, self.first = exe, n, air, first
        self.port, self.dir = 4410 + n, os.path.join(work, f"node{n}")
        shutil.rmtree(self.dir, ignore_errors=True)
        os.makedirs(self.dir)
        self.log = os.path.join(self.dir, "log")
        self.phone, self.id = None, b""  # id: its Sentinel Link id, from its details

    def start(self):
        env = dict(os.environ, RFS_AIR=str(self.air), RFS_FIRST=str(self.first))
        self.proc = subprocess.Popen([self.exe, "-s", "-d", self.dir + "/fs", "-h", str(16 + self.n), "-p", str(self.port)],
                                     env=env, stdout=open(self.log, "ab"), stderr=subprocess.STDOUT, cwd=self.dir)
        for _ in range(100):
            time.sleep(0.2)
            try:
                self.phone = Phone(self.port)
                return
            except Exception:
                pass
        raise RuntimeError(f"node {self.n} does not answer")

    def kill(self):
        try:
            self.phone.close()
        except Exception:
            pass
        self.proc.send_signal(signal.SIGKILL)
        self.proc.wait()

    def region(self, code):
        lora = self.phone.localNode.localConfig.lora
        a = admin_pb2.AdminMessage()
        a.set_config.lora.CopyFrom(lora)
        a.set_config.lora.region = code
        self.admin(a)

    def admin(self, a):
        me = self.phone.myInfo.my_node_num
        self.phone.sendData(a, destinationId=me, portNum=portnums_pb2.ADMIN_APP, wantAck=True)

    def text(self):
        return open(self.log, "rb").read().decode("utf-8", "replace")


class Air:
    """The LoRa channel: what a node transmits reaches the others (as Meshtasticator does it), and is written down."""

    def __init__(self, nodes):
        self.nodes, self.sent, self.lock = nodes, [], threading.Lock()
        pub.subscribe(self.on, "meshtastic.receive")

    def on(self, packet, interface):
        if packet.get("decoded", {}).get("portnum") != "SIMULATOR_APP":
            return
        c = mesh_pb2.Compressed.FromString(packet["decoded"]["payload"])
        with self.lock:
            self.sent.append((time.time(), interface, packet["from"], c.portnum, bytes(c.data)))
        for n in self.nodes:
            if n.phone is None or n.phone is interface:
                continue
            p = mesh_pb2.MeshPacket()
            p.CopyFrom(packet["raw"])
            p.rx_snr, p.rx_rssi = 5, -80
            t = mesh_pb2.ToRadio(packet=p)
            try:
                n.phone._sendToRadio(t)
            except Exception:
                pass

    def ours(self, node=None, versions=(1, 5), relayed=False):
        """Our packets as the app opens them: (time, origin, number, version, body). [node]: the ones it made, or with
        [relayed] the ones of other boards that it passed on, as every Meshtastic node does."""
        out = []
        for t, i, who, port, b in list(self.sent):
            if port == portnums_pb2.PRIVATE_APP and b[:1] == b"R" and b[1] in versions and (
                    node is None or i is node.phone and (b[6:14] != node.id) == relayed):
                out.append((t, b[6:14], struct.unpack(">I", b[14:18])[0], b[1], AESGCM(b"k" * 32).decrypt(b[6:18], b[18:], b[:18])))
        return out


def shape(phone):
    return {"region": phone.localNode.localConfig.lora.region, "preset": phone.localNode.localConfig.lora.modem_preset,
            "bluetooth": str(phone.localNode.localConfig.bluetooth), "device": str(phone.localNode.localConfig.device),
            "channels": [(c.role, c.settings.name) for c in phone.localNode.channels], "firmware": phone.metadata.firmware_version}


def main(ours, stock, work):
    a, b, plain = Node(ours, work, 1, 70), Node(ours, work, 2, 40, 500), Node(stock, work, 3, 0)
    for n in (a, b, plain):
        n.start()
    air = Air([a, b, plain])
    s, m = shape(plain.phone), shape(a.phone)
    check("same settings, channels and version for the phone as stock Meshtastic", s == m, "" if s == m else (s, m))
    try:
        a.phone.setup(SETUP)
        time.sleep(1)
        t = a.phone.info()
        for n, said in ((a, t), (b, b.phone.info())):
            n.id = bytes.fromhex(re.search("id=([0-9a-f]{16});", said).group(1))
        check("fresh board: setup taken, no region said", "state=noregion;" in t and "alone=0;" not in t, t)
        a.phone.command(b"\1\7\x0f\xff\x1f")
        time.sleep(3)
        check("records over the serial link next to Meshtastic's own frames", sum(r[0] == 1 for r in a.phone.records) > 20)
        for n in (a, b, plain):
            n.region(3)
        b.phone.setup(SETUP)
        time.sleep(2)
        t0 = time.time()
        while time.time() - t0 < 300 and not (air.ours(a) and air.ours(b)):
            time.sleep(1)
        check("region set by the phone's admin message: both boards start sending, the phone silent", air.ours(a) and air.ours(b),
              f"after {time.time() - t0:.0f} s (45 s of them the serial link's own)")
        time.sleep(240)
        for n in (a, b):
            mine, passed = air.ours(n), air.ours(n, relayed=True)
            names = set(re.findall(rb"(?:net|camera|tag)-\d+", b"".join(x[4] for x in mine)))
            gaps = [y[0] - x[0] for x, y in zip(mine, mine[1:])]
            # The board's own clock: on the air, Meshtastic's queue and random wait bring two packets closer or further apart.
            given = [int(x) for x in re.findall(r"BENCH handed over at (\d+)", n.text())]
            pace = min(y - x for x, y in zip(given, given[1:]))
            check(f"board {n.n}: every packet opens, numbers go up, short packets used, 2 s apart",
                  all(y[2] > x[2] for x, y in zip(mine, mine[1:])) and any(x[3] == 5 for x in mine) and len(given) >= len(mine) and pace >= 2000,
                  f"{len(mine)} packets, {len(names)} of {n.air} devices named, shortest gap {pace} ms, on the air {min(gaps):.1f} s")
            check(f"board {n.n}: every device sent", len(names) >= n.air, len(names))
            print(f"board {n.n} sent {[(round(x[0] - t0), x[2], x[3]) for x in mine]}; passed on {[(round(x[0] - t0), x[2]) for x in passed]}")
            if len(names) < n.air:  # why did it go quiet? Its own words, asked last: asking counts as a phone
                lines = [x for x in n.text().splitlines() if re.search(r"RFSentinel|util|TX|tx|queue|Queue|WARN|ERROR|disconnect|client", x)]
                print("\n".join(lines[-150:]))
                try:
                    print("info:", n.phone.info())
                except Exception as e:
                    print("info failed:", e)
        # The very first packet may leave before any camera was heard; module_test.cpp has the strict order.
        first = [x[4] for x in air.ours(a)][:2]
        check("watchlist matches go first", any(b"camera" in x and b"CAMERA" in x for x in first),
              [re.findall(rb"(?:net|camera|tag)-\d+", x) for x in first])
        c = Phone(a.port)
        ch = [(x.role, x.settings.name) for x in c.localNode.channels][:3]
        c.close()
        check("the RFSentinel channel is in the first free slot, the primary untouched", ch[1] == (2, "RFSentinel") and ch[0][0] == 1, ch)

        last = max(x[2] for x in air.ours(a))
        n0 = len(air.ours())
        a.kill()
        time.sleep(1)
        a.start()
        t0 = time.time()
        while time.time() - t0 < 120 and not [x for x in air.ours()[n0:] if x[1] == a.id]:
            time.sleep(1)
        new = [x for x in air.ours()[n0:] if x[1] == a.id]
        check("power cut and cold start, no phone command: sends by itself with a new number", new and min(x[2] for x in new) > last, f"after {time.time() - t0:.0f} s")
        t = a.phone.info()
        check("starts counted, region kept", "boots=2;" in t and "noregion" not in t, t)

        now, number = int(time.time()), [0]

        def order(command, seq, target=a.id):  # as the app: from the other node, on the group's channel
            number[0] += 1
            head = b"R\x06GRP1PHONE001" + struct.pack(">I", number[0])
            body = b"\0" + struct.pack(">II", int(time.time()), seq) + target + bytes([command])
            b.phone.sendData(head + AESGCM(b"k" * 32).encrypt(head[6:18], body, head), portNum=portnums_pb2.PRIVATE_APP, channelIndex=1)

        def answer(seq):
            for _ in range(60):
                for x in air.ours(a, (7,)):
                    if x[4][9] & 4 and x[4][5:9] == struct.pack(">I", seq):
                        return x[4]
                time.sleep(0.5)
        order(2, now)
        r = answer(now)
        check("stop command over LoRa from another node: answered, the watch stops", r and b"stopped" in r and "state=stopped;" in a.phone.info(), r)
        order(1, now - 5)
        order(1, now + 1, b"NOTTHIS1")
        time.sleep(8)
        check("old and wrongly addressed commands change nothing", "state=stopped;" in a.phone.info())
        order(1, now + 2)
        r = answer(now + 2)
        check("watch command: answered, the board watches again", r and r[9] & 1 and "state=stopped;" not in a.phone.info(), r)

        for i in range(300):  # hostile frames on the serial link, whole and broken
            n = os.urandom(1)[0] % 64
            a.phone._writeBytes(b"\x94\xc5" + struct.pack(">H", n if i % 3 else 600) + os.urandom(n))
        time.sleep(2)
        check("300 random serial frames: still answers", a.phone.info().startswith("rfs=1;") and a.proc.poll() is None)
        check("no node died", all(n.proc.poll() is None for n in (a, b, plain)))
    finally:
        for n in (a, b, plain):
            n.kill()
    return results.count(False)


if __name__ == "__main__":
    code = main(*sys.argv[1:4])
    sys.stdout.flush()
    os._exit(1 if code else 0)
