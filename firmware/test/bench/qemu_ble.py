#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""The whole board firmware in Espressif's QEMU, its Bluetooth joined to an emulated phone (Bumble), its WiFi made up
(EmuRadio.cpp). Flash is a file, so restarts, power cuts and updates are real. Run by: bench.py qemu
"""
import asyncio
import collections
import glob
import inspect
import logging
import os
import random
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time

from bumble import hci, ll
from bumble.controller import Controller
from bumble.core import UUID
from bumble.device import Device
from bumble.host import Host
from bumble.link import LocalLink
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport import open_transport
from bumble.transport.common import AsyncPipeSink
from meshtastic.protobuf import admin_pb2, mesh_pb2, portnums_pb2

QEMU = os.environ.get("QEMU", "/opt/qemu/bin/qemu-system-xtensa")
RFS = "e5f0b00%d-5246-5345-4e54-494e454c0000"
TORADIO, FROMRADIO = UUID("f75c76d2-129e-4dad-a1dd-7866124401e7"), UUID("2c55e69e-4993-11ed-b878-0242ac120002")
CONFIG = bytes([1, 7, 15, 0xFF, 0x1F])
CRASH = re.compile(r"Guru Meditation|EMU CRASH|abort\(\)|assert failed|Stack canary|heap corrupt|CORRUPT|Backtrace:|ok 0$", re.M)


class Trace(logging.Handler):
    """The last Bluetooth traffic, shown when a step gets no answer."""

    def __init__(self):
        super().__init__(logging.DEBUG)
        self.lines = collections.deque(maxlen=120)
        log = logging.getLogger("bumble")
        log.setLevel(logging.DEBUG)
        log.addHandler(self)
        log.propagate = False

    def emit(self, record):
        said = re.sub(r"\x1b\[[0-9;]*m", "", record.getMessage())
        if "ADVERTISING_REPORT" not in said.upper() and "AdvInd" not in said:
            self.lines.append(f"{time.time() % 1000:.2f} {said[:300]}")


class Board:
    """One flash file; each start() is a power-on."""

    def __init__(self, flash, port, machine="esp32s3"):
        self.flash, self.port, self.machine, self.log = flash, port, machine, flash + ".log"
        self.proc, self.runs = None, 0
        open(self.log, "w").close()

    def start(self):
        # The board's console goes to a file: through stdio this QEMU shows nothing of it.
        self.runs += 1
        self.out = open(self.log, "ab")
        self.proc = subprocess.Popen(
            [QEMU, "-M", self.machine, "-display", "none", "-monitor", f"tcp:127.0.0.1:{self.port + 100},server=on,wait=off", "-m", "4M" if self.machine == "esp32" else "8M",
             "-drive", f"file={self.flash},if=mtd,format=raw", "-serial", f"file:{self.log}.{self.runs:03d}", "-serial", "null",
             "-serial", f"tcp:127.0.0.1:{self.port},server=on,wait=off",
             "-global", f"driver=timer.{self.machine}.timg,property=wdt_disable,value=true"],
            stdout=self.out, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)

    def cut(self, late=True):
        """The power goes, now. [late]: the emulated flash says "written" before the file has it: those writes still land."""
        if self.proc:
            if late:
                try:
                    with socket.create_connection(("127.0.0.1", self.port + 100), 5) as s:
                        s.sendall(b"stop\n")
                        time.sleep(0.5)
                except OSError:
                    pass
            self.proc.send_signal(signal.SIGKILL)
            self.proc.wait()
            self.proc = None

    def where(self, elf):
        """What both processor cores are doing, a few times over: names the function a silent board hangs in."""
        pcs, levels = [], []
        with socket.create_connection(("127.0.0.1", self.port + 100), 5) as s:
            s.settimeout(1)
            for _ in range(6):
                s.sendall(b"info registers -a\n")
                said = b""
                try:
                    while said.count(b"PC=") < 2:
                        said += s.recv(65536)
                except OSError:
                    pass
                levels.append(re.findall(rb"\bPS=([0-9a-f]{8})", said))
                pcs += re.findall(rb"\bPC=([0-9a-f]{8})", said) + re.findall(rb"\bA0?0=([0-9a-f]{8})", said)
                time.sleep(0.3)
        tool = glob.glob(os.path.expanduser("~/.platformio/packages/toolchain-xtensa-esp*/bin/xtensa-esp32s3-elf-addr2line"))
        # A return address holds the call size in its two highest bits: code is at 0x4.......
        code = [f"0x{(int(x, 16) & 0x3FFFFFFF) | 0x40000000:x}" for x in pcs]
        said = f"PS of both cores, six times: {levels}\n" + (said.decode("utf-8", "replace")[:1500] if not pcs else "")
        return said + (subprocess.run([tool[0], "-pfCe", elf] + code, capture_output=True, text=True).stdout if tool else " ".join(code))

    def stack(self, elf):
        """Core 0: the return addresses on its stack, and the list it goes round in when it hangs in vListInsert."""
        with socket.create_connection(("127.0.0.1", self.port + 100), 5) as s:
            s.settimeout(1)

            def ask(line, until):
                s.sendall(line.encode() + b"\n")
                said = b""
                try:
                    while said.count(until) < 1 or not said.rstrip().endswith(b"(qemu)"):
                        said += s.recv(65536)
                except OSError:
                    pass
                return said.decode("utf-8", "replace")

            def words(at, n):
                return [int(x, 16) for row in re.findall(r"^[0-9a-f]+:((?: 0x[0-9a-f]+)+)", ask(f"x /{n}xw {at:#x}", b"0x"), re.M) for x in row.split()]

            regs = {int(n): int(v, 16) for n, v in re.findall(r"\bA(\d\d)=([0-9a-f]{8})", ask("info registers", b"A15="))}
            out = " ".join(f"a{n}={v:08x}" for n, v in sorted(regs.items())) + "\n"
            tools = glob.glob(os.path.expanduser("~/.platformio/packages/toolchain-xtensa-esp*/bin/xtensa-esp32s3-elf-"))
            tools = tools or [x[:-2] for x in glob.glob(os.path.expanduser("~/.platformio/packages/toolchain-xtensa-esp*/bin/xtensa-esp32s3-elf-nm"))]
            code = [f"0x{(x & 0x3FFFFFFF) | 0x40000000:x}" for x in words(regs.get(1, 0) - 16, 400)
                    if x >> 30 == 2 and ((x & 0x3FFFFFFF) >> 20) in range(0x20, 0x28) or x >> 30 == 2 and (x & 0x3FFFFFFF) >> 16 in range(0x37, 0x3E)]
            if not tools:
                return out + " ".join(code)
            out += subprocess.run([tools[0] + "addr2line", "-pfCie", elf] + code[:60], capture_output=True, text=True).stdout
            names = sorted((int(x[0], 16), x[2]) for x in (l.split() for l in subprocess.run([tools[0] + "nm", elf], capture_output=True, text=True).stdout.splitlines()) if len(x) == 3)
            for r in (2, 3):
                at = regs.get(r, 0)
                near = [x for x in names if x[0] <= at][-1:]
                out += f"a{r} is {at:#x}, after {near}\n"
                for _ in range(8):  # value, next, previous, owner, list
                    w = words(at, 5)
                    if len(w) < 5:
                        break
                    name = b"".join(struct.pack("<I", x) for x in words(w[3], 40)) if w[3] >> 20 == 0x3FC else b""
                    out += f"  {at:#x}: " + " ".join(f"{x:08x}" for x in w) + " " + str(re.findall(rb"[A-Za-z][\w ]{3,}", name)[:2]) + "\n"
                    at = w[1]
        return out

    def text(self):
        said = b""
        for name in [self.log] + [f"{self.log}.{n:03d}" for n in range(1, self.runs + 1)]:
            if os.path.exists(name):
                with open(name, "rb") as f:
                    said += f.read()
        return said.decode("utf-8", "replace")

    def starts(self):
        return self.text().count("EMU start, reset reason")

    def crashes(self):
        return CRASH.findall(self.text())


class Keys(PairingDelegate):
    def __init__(self, board):
        super().__init__(PairingDelegate.IoCapability.KEYBOARD_INPUT_ONLY)
        self.board, self.asked = board, 0

    async def get_number(self):
        self.asked += 1
        for _ in range(100):  # the PIN on the board's screen, from its log
            pin = re.findall(r"passkey (\d{6})", self.board.text())
            if pin:
                return int(pin[-1])
            await asyncio.sleep(0.05)
        return 123456


class Air(LocalLink):
    """Bumble 0.0.236 says data comes from the sender's random address, also when it is connected with its public one, as the
    board is: the phone would drop all of it. Later versions name the sender themselves."""

    if "destination_address" in inspect.signature(LocalLink.send_acl_data).parameters:
        def send_acl_data(self, sender_controller, destination_address, transport, data):
            own = sender_controller.le_connections.get(destination_address)
            to = self.find_le_controller(destination_address)
            if own and to:
                asyncio.get_running_loop().call_soon(to.on_link_acl_data, own.self_address, transport, data)


class Radio(Controller):
    """The board's controller, as the ESP32's behaves where Bumble's differs."""

    le_features = Controller.le_features & ~hci.LeFeatureMask.LE_EXTENDED_ADVERTISING  # or it reports adverts in a form never asked for
    ACL = 251  # NimBLE's buffers hold 255 bytes with the header, it drops anything longer; a real controller cuts it up

    def on_link_acl_data(self, sender_address, transport, data):
        connection = self.le_connections.get(sender_address)
        for at in range(0, len(data) if connection else 0, self.ACL):
            part = data[at:at + self.ACL]
            self.send_hci_packet(hci.HCI_AclDataPacket(connection.handle, 1 if at else 2, 0, len(part), part))


class World:
    """The air: the board's controller, the phone's, and other devices' adverts."""

    def __init__(self, board):
        self.board = board
        self.link = Air()
        self.records, self.adverts, self.transport = [], 0, None

    async def attach(self):
        for _ in range(100):
            try:
                self.transport = await open_transport(f"tcp-client:127.0.0.1:{self.board.port}")
                break
            except OSError:
                await asyncio.sleep(0.05)
        self.ctrl = Radio("board", host_source=self.transport.source, host_sink=self.transport.sink, link=self.link,
                               public_address="C0:DE:00:00:00:01")

    async def detach(self):
        if self.transport:
            self.link.remove_controller(self.ctrl)
            await self.transport.close()
            self.transport = None

    def make_phone(self):
        c = Controller("phone", link=self.link)
        host = Host()
        host.controller = c
        c.host = AsyncPipeSink(host)
        self.phone = Device(name="phone", address=hci.Address("F0:F1:F2:F3:F4:F5"), host=host)
        self.keys = Keys(self.board)
        self.phone.pairing_config_factory = lambda connection: PairingConfig(sc=True, mitm=True, bonding=True, delegate=self.keys)

    async def crowd(self, per_second=150):
        """Other devices' adverts, for as long as the board scans."""
        while True:
            await asyncio.sleep(0.05)
            if self.transport and getattr(self.ctrl, "le_scan_enable", 0):
                for _ in range(per_second // 20):
                    n = random.randrange(100)
                    ad = bytes([2, 1, 6, 9, 9]) + b"emu-%04d" % n
                    self.ctrl.on_ll_advertising_pdu(ll.AdvInd(hci.Address(f"C2:00:00:00:00:{n:02X}"), ad))
                    self.adverts += 1

    async def step(self, name, what, seconds=30):
        self.at = name
        return await asyncio.wait_for(what, seconds)

    async def connect(self, timeout=60):
        self.at = "advertising"
        found = asyncio.get_running_loop().create_future()

        def heard(a):
            if a.address == self.ctrl_address(a) and not found.done():
                found.set_result(a.address)

        self.phone.on("advertisement", heard)
        await self.phone.start_scanning(filter_duplicates=False)
        try:
            address = await asyncio.wait_for(found, timeout)
        finally:
            await self.phone.stop_scanning()
            self.phone.remove_listener("advertisement", heard)
        self.conn = await self.step("connecting", self.phone.connect(address), 20)
        known = await self.phone.keystore.get(str(address))
        await self.step("pairing", self.conn.encrypt() if known else self.conn.pair(), 60)
        from bumble.device import Peer
        self.peer = Peer(self.conn)
        await self.step("MTU", self.peer.request_mtu(517))
        await self.step("services", self.peer.discover_services())
        for s in self.peer.services:
            await self.step("characteristics", s.discover_characteristics())
        return address

    def ctrl_address(self, a):
        name = str(a.data)
        return a.address if ("meshtastic" in name.lower() or "RFS-Relay" in name or "6ba1b218" in name.lower() or "e5f0b000" in name.lower()) else None

    def chr(self, uuid):
        found = self.peer.get_characteristics_by_uuid(UUID(uuid) if isinstance(uuid, str) else uuid)
        if not found:
            raise RuntimeError(f"no characteristic {uuid}")
        return found[0]

    async def info(self):
        return bytes(await self.chr(RFS % 1).read_value()).decode()

    async def subscribe(self):
        await self.chr(RFS % 3).subscribe(self.take)

    def take(self, value):
        p = 0
        value = bytes(value)
        while p + 3 <= len(value):
            n = 3 + struct.unpack_from("<H", value, p + 1)[0]
            assert p + n <= len(value), "a record cut in two"
            self.records.append(value[p:p + n])
            p += n

    async def command(self, b):
        await self.chr(RFS % 2).write_value(b, with_response=True)

    async def setup(self, blob, upto=None):
        for off in range(0, len(blob), 400):
            if upto is not None and off >= upto:
                return
            await self.command(struct.pack("<BHH", 5, off, len(blob)) + blob[off:off + 400])

    async def vanish(self):
        """The phone is gone without a word: the board's controller finds out by itself."""
        for peer, c in list(self.ctrl.le_connections.items()):
            del self.ctrl.le_connections[peer]
            self.ctrl.send_hci_packet(hci.HCI_Disconnection_Complete_Event(status=0, connection_handle=c.handle, reason=8))
        for c in list(self.phone.host.controller.le_connections.values()):
            self.phone.host.controller.le_connections.clear()
            self.phone.host.controller.send_hci_packet(hci.HCI_Disconnection_Complete_Event(status=0, connection_handle=c.handle, reason=8))
        await asyncio.sleep(0.05)

    # ---- Meshtastic's own service, as its app uses it.
    async def mesh_config(self):
        await self.chr(TORADIO).write_value(mesh_pb2.ToRadio(want_config_id=4242).SerializeToString(), with_response=True)
        out, idle = [], 0
        while idle < 40:
            b = bytes(await self.chr(FROMRADIO).read_value())
            if not b:
                idle += 1
                await asyncio.sleep(0.05)
                continue
            idle = 0
            out.append(mesh_pb2.FromRadio.FromString(b))
            if out[-1].config_complete_id == 4242:
                break
        return out

    async def admin(self, me, msg):
        p = mesh_pb2.MeshPacket(to=me, id=random.getrandbits(31) | 1, want_ack=True)
        p.decoded.portnum = portnums_pb2.ADMIN_APP
        p.decoded.payload = msg if isinstance(msg, bytes) else msg.SerializeToString()
        await self.chr(TORADIO).write_value(mesh_pb2.ToRadio(packet=p).SerializeToString(), with_response=True)


def kind(records, k):
    return [r for r in records if r[0] == k]


def big_setup(size=10800):
    b = b"\1\1" + b"k" * 32 + b"GRP1" + b"c" * 32 + b"\5Board" + b"\1\6CAMERA"
    rules = []
    while len(b) + 2 + sum(map(len, rules)) < size:
        rules.append(b"\1\x50\0\6%06X\x0cfiller label" % len(rules))
    return b + struct.pack("<H", len(rules)) + b"".join(rules) + b"\2\1\1"


def fnv(b):
    h = 2166136261
    for x in b:
        h = ((h ^ x) * 16777619) & 0xFFFFFFFF
    return "%x" % h


async def until(what, seconds, step=0.2):
    end = time.time() + seconds
    while time.time() < end:
        if what():
            return True
        await asyncio.sleep(step)
    return False


def busy(board, image):
    try:
        print("busy with:\n" + board.where(image[:-4] + ".elf")[:2500], flush=True)
        print("core 0:\n" + board.stack(image[:-4] + ".elf"), flush=True)
    except Exception as x:
        print("no answer from the emulator:", x, flush=True)


async def driver(image, work):
    """Does the board stop with ESP-IDF's serial driver, and where? The scenario runs without it."""
    for i in range(2):
        flash = os.path.join(work, "qemu-driver.bin")
        shutil.copy(image, flash)
        with open(flash, "r+b") as f:
            f.seek(0x7FF0)
            f.write(b"D")
            f.seek(0, 2)
            f.write(b"\xff" * (8 * 1024 * 1024 - f.tell()))
        board = Board(flash, 5581)
        world = World(board)
        world.make_phone()
        await world.phone.power_on()
        crowd = asyncio.create_task(world.crowd())
        board.start()
        await world.attach()
        t = time.time()
        try:
            await world.connect(180)
            await world.subscribe()
            await world.command(CONFIG)
            t = time.time()
            while time.time() < t + 60:
                await world.setup(big_setup())
                await world.info()
            print(f"      serial driver, start {i}: 60 s without a stop", flush=True)
        except Exception as e:
            print(f"      serial driver, start {i}: stopped {time.time() - t:.0f} s after the relay began, {type(e).__name__} {e}", flush=True)
            print("      end of its console: " + board.text()[-300:].replace("\n", " | "))
            busy(board, image)
        crowd.cancel()
        await world.detach()
        board.cut()


async def scenario(image, work, cycles):
    results = []

    def check(name, ok, seen=""):
        results.append(ok)
        print(f"{'PASS' if ok else 'FAIL'}  {name}{'  [' + str(seen) + ']' if seen != '' else ''}", flush=True)

    flash = os.path.join(work, "qemu-flash.bin")
    shutil.copy(image, flash)
    with open(flash, "r+b") as f:
        f.seek(0, 2)
        f.write(b"\xff" * (8 * 1024 * 1024 - f.tell()))
    trace = Trace()
    board = Board(flash, 5571)
    world = World(board)
    world.make_phone()
    await world.phone.power_on()  # until then it ignores every answer of its own radio
    crowd = asyncio.create_task(world.crowd())

    async def on():
        board.start()
        await world.attach()

    async def off(late=True):
        await world.detach()
        board.cut(late)

    try:
        await on()
        try:
            await world.connect(180)
        except Exception as e:
            print("no link:", world.at, type(e).__name__, e, "advertising sets:", list(getattr(world.ctrl, "advertising_sets", [])))
            raise
        check("erased board: starts, advertises, pairs with its PIN", world.keys.asked == 1)
        t = await world.info()
        check("details readable", t.startswith("rfs=1;fw="), t)
        await world.subscribe()
        await world.command(CONFIG)
        await asyncio.sleep(15)
        w, b, s, n = (len(kind(world.records, k)) for k in (1, 2, 3, 4))
        check("relay: WiFi, Bluetooth and status records at once", w > 20 and b > 20 and s > 5, f"{w} WiFi, {b} Bluetooth, {s} status")
        notes = [r[3:].decode() for r in kind(world.records, 4)]
        check("the board says why it last started", any(x.startswith("last start: ") for x in notes), "; ".join(x for x in notes if "last start" in x))
        blob = big_setup()
        await world.setup(blob)
        await asyncio.sleep(3)
        t = await world.info()
        # A board without PSRAM may have no room for it beside the relay: then it waits on flash until the phone leaves.
        check("10.8 KB watch setup kept while relaying", f"alone={fnv(blob)};" in t and ("state=noregion;" in t or "state=waiting;" in t), t)
        cfg = await world.mesh_config()
        me = next(m.my_info.my_node_num for m in cfg if m.HasField("my_info"))
        lora = next(m.config.lora for m in cfg if m.HasField("config") and m.config.HasField("lora"))
        check("Meshtastic's own app data on the same connection", me > 0 and lora.region == 0, f"{len(cfg)} messages")
        a = admin_pb2.AdminMessage()
        a.set_config.lora.CopyFrom(lora)
        a.set_config.lora.region = 3
        starts = board.starts()
        try:
            await world.admin(me, a)
        except Exception as e:  # the board may switch Bluetooth off before it answers: the phone sees a failed write
            print("      region write ended with", type(e).__name__)
        check("region set by the phone: the board restarts by itself", await until(lambda: board.starts() > starts, 90))
        await world.detach()
        await world.attach()  # the controller restarts with the board
        await world.vanish()
        await world.connect(180)
        check("bond kept: no new pairing", world.keys.asked == 1, f"PIN asked {world.keys.asked} times")
        t = await world.info()
        check("setup and region kept, reset reason is a restart asked for", f"alone={fnv(blob)};" in t and "noregion" not in t and "nomemory" not in t and "waiting" not in t and "reset=3;" in t, t)
        check("no crash so far", not board.crashes(), board.crashes()[:3])

        starts, slow = board.starts(), 0
        for i in range(cycles):
            world.records.clear()
            if not world.conn or i:
                try:
                    await world.connect(60)
                except (asyncio.TimeoutError, Exception) as e:
                    slow += 1
                    print("      cycle", i, type(e).__name__, str(e)[:80])
                    if board.crashes() or slow > 5:
                        break
                    continue
            try:
                await world.subscribe()
                await world.command(CONFIG)
                if i % 3 == 0:
                    await world.setup(big_setup(3000 + 97 * i), upto=random.choice([400, 1600, None]))
                await asyncio.sleep(random.random() * 2)
                await (world.vanish() if i % 2 else world.conn.disconnect())
            except Exception as e:
                print("      cycle", i, type(e).__name__, str(e)[:80])
            await asyncio.sleep(random.random() * 0.6)
            if board.crashes():
                break
        check(f"{cycles} connections, half of them lost without a word, setups cut short", not board.crashes() and board.starts() == starts and slow <= 1,
              f"{board.starts() - starts} restarts, {slow} failed connections, crashes {board.crashes()[:3]}")

        bad, abrupt = 0, 0
        for i in range(14):  # power cuts, some while the setup is written to flash
            try:
                await world.connect(90)
                await world.subscribe()
                await world.command(CONFIG)
                await world.setup(big_setup(9000 + i * 50))
                await asyncio.sleep(random.random() * 0.6)
            except Exception as e:
                print("      power cut", i, type(e).__name__, str(e)[:80])
            await off(i < 8)
            await on()
            await world.vanish()
            try:
                await world.connect(120)
                t = await world.info()
                if "alone=0;" in t or "noregion" in t:
                    if i < 8:
                        bad += 1
                    else:
                        abrupt += 1
                    print("      after power cut", i, t, "|".join(re.findall(r"[^\n]*(?:RFSentinel|littlefs|LittleFS|vfs_api)[^\n]*", board.text().split("EMU start")[-1])[:12]), flush=True)
                await world.conn.disconnect()
            except Exception as e:
                if i < 8:
                    bad += 1
                else:
                    abrupt += 1
                print("      after power cut", i, type(e).__name__, str(e)[:80])
        check("8 power cuts around the flash write: starts, bond, region and a setup kept", not bad and world.keys.asked == 1, f"{bad} bad, PIN asked {world.keys.asked} times")
        print(f"      6 more, without the flash writes QEMU still had to do: {abrupt} bad", flush=True)
        await world.connect(90)  # the largest setup, alone: does WiFi still find room?
        await world.subscribe()
        await world.command(CONFIG)
        await world.setup(blob)
        await asyncio.sleep(3)
        await world.conn.disconnect()
        await asyncio.sleep(50)
        await world.connect(90)
        t = await world.info()
        check("alone with a 10.8 KB setup: WiFi listens too", f"alone={fnv(blob)};" in t and "nowifi" not in t and "nomemory" not in t, t)
        await world.conn.disconnect()
        await asyncio.sleep(20)  # alone, listening
        check("no crash in the whole run", not board.crashes(), board.crashes()[:3])
        for name in ("loopTask", "nimble_host", "Tmr Svc", "rfs-led"):
            left = [int(x) for x in re.findall(rf"EMU stack left {name} (\d+)", board.text())]
            if left:
                check(f"stack of {name}: over 500 bytes never used", min(left) > 500, f"{min(left)} left")
        low = [int(x) for x in re.findall(r"EMU heap \d+ lowest (\d+)", board.text())]
        seen, last = None, []
        for line in board.text().splitlines():  # what the board did each time a new low was seen
            m = re.search(r"EMU heap (\d+) lowest (\d+)", line)
            if m and m[2] != seen:
                print("      memory", line.strip()[-60:], "after:", " | ".join(last), flush=True)
                seen = m[2]
            elif "RFSentinel" in line or "EMU wifi" in line or "EMU start" in line:
                last = (last + [re.sub(r"\x1b\[\d*m", "", line).strip()[-90:]])[-4:]
        check("internal memory never under 12 KB", bool(low) and min(low) > 12000, f"lowest {min(low) if low else '?'}")
    except Exception:
        print("last traffic:\n" + "\n".join(trace.lines))
        print("board log:\n" + board.text()[-9000:], flush=True)
        busy(board, image)
        raise
    finally:
        crowd.cancel()
        await off()
    return results.count(False)


if __name__ == "__main__":
    random.seed(1)
    asyncio.run(driver(sys.argv[1], sys.argv[2]))
    sys.exit(1 if asyncio.run(scenario(sys.argv[1], sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 40)) else 0)
