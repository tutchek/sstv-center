#!/usr/bin/env python3
"""Runs the built SSTV Link (build/sstvlink.elf) in Unicorn against a simulated companion.

  emu.py tx DIR NAME    plays DIR/NAME.stream; what the tone generator did goes to DIR/NAME.tx.wav
  emu.py rx DIR NAME    feeds DIR/NAME.tx.wav to the ADC; what came over USB goes to DIR/NAME.rx.wav
  emu.py jam DIR NAME   the same with USB from the radio jammed on the way, and from the keying on
  emu.py guard          refusals and safety stops
  emu.py sound          the speaker on reception and transmission, from the keys and the companion
  emu.py vfo            a new frequency: the app hands over to the loader and is started again

Time T counts 48 MHz cycles: every service costs what it does on the radio (a tone write 150 us, a USB packet
60 us, an LCD page 1.5 ms, a key scan 0.4 ms).
"""
import array, concurrent.futures, math, pathlib, re, struct, sys, wave
from unicorn import *
from unicorn.arm_const import *
from elftools.elf.elffile import ELFFile

HERE = pathlib.Path(__file__).resolve().parent
SDK = (HERE / "../sdk/app_api.h").read_text(encoding="utf8")
MS = 48000
RAM, API, STUB, FB, SL, STR, END = 0x20000000, 0x20030000, 0x20031000, 0x20032000, 0x20032400, 0x20032800, 0x20033000

# the table's fields, in order, from the header itself
body = SDK[SDK.index("typedef struct app_api {"):SDK.index("} app_api_t;")]
body = re.sub(r"/\*.*?\*/", "", body, flags=re.S)
FIELDS = []
for st in body.split(";")[3:]:
    m = re.search(r"\(\*\s*(\w+)\)\s*\(", st) or re.search(r"(\w+)\s*$", st.strip())
    if m and st.strip():
        FIELDS.append(m.group(1))
assert FIELDS[0] == "fb" and FIELDS.index("serial_read") * 4 + 4 == 368, FIELDS.index("serial_read") * 4 + 4


CRC = []
for c in range(256):
    for _ in range(8):
        c = (c << 1 ^ 7) & 255 if c & 128 else c << 1
    CRC.append(c)


def crc8(b):
    c = 0
    for x in b:
        c = CRC[c ^ x]
    return c


def frame(t, *p):
    p = bytes(p[0]) if p and isinstance(p[0], (bytes, bytearray)) else bytes(p)
    b = bytes([t, len(p)]) + p
    return b"\xa5\x5a" + b + bytes([crc8(b)])


class Radio:
    def __init__(self, host, tx_freq=14550000, tx_state=0, adc=None, key=None, idle=250, leds=0x9062):
        self.idle = idle         # cycles an empty serial poll takes: more skips idle loops
        self.T, self.host, self.adc, self.key = 0, host, adc, key
        self.tx_freq, self.tx_state = tx_freq, tx_state
        self.jams, self.tries = 10**9, 0
        self.leds = leds         # REG_33: receive LED on, or a failed read
        self.tones, self.regs, self.on_air = [], {0x33: self.leds, 0x30: 0xBFF1, 0x71: 0x1234}, None
        self.airtime = []
        self.inq = []            # (time, bytes) on the way to the radio
        self.ring = bytearray()
        self.lapped = 0; self.seen = 0
        self.cfg, self.af, self.path, self.snd, self.saves = 255, None, None, [], []
        self.tim = None
        self.maxstack = 0
        u = self.u = Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS)
        u.mem_map(RAM, 0x40000)
        for b in (0x40000000, 0x40010000, 0x40012000, 0x40020000, 0x40021000):
            u.mem_map(b, 0x1000)
        with open(HERE / "../build/sstvlink.elf", "rb") as f:
            e = ELFFile(f)
            for s in e.iter_segments():
                if s["p_type"] == "PT_LOAD" and s["p_filesz"]:
                    u.mem_write(s["p_paddr"], s.data())
            self.entry = e.header["e_entry"]
        t = bytearray(struct.pack("<BBH", 1, 5, 4 + 4 * len(FIELDS)))
        self.stub = {}
        for i, n in enumerate(FIELDS):
            a = {"fb": FB, "status_line": SL}.get(n)
            if a is None:
                a = STUB + 4 * i
                u.mem_write(a, b"\x70\x47\x00\xbf")
                self.stub[a] = n
                a |= 1
            t += struct.pack("<I", a)
        u.mem_write(API, bytes(t))
        u.hook_add(UC_HOOK_CODE, self.call, begin=STUB, end=STUB + 4 * len(FIELDS))
        u.hook_add(UC_HOOK_MEM_READ, self.cndtr, begin=0x4002000C, end=0x4002000F)
        u.hook_add(UC_HOOK_MEM_WRITE, self.timer, begin=0x40000400, end=0x40000403)

    def run(self):
        u = self.u
        u.reg_write(UC_ARM_REG_SP, 0x20028000)
        u.reg_write(UC_ARM_REG_LR, END | 1)
        u.reg_write(UC_ARM_REG_R0, API)
        u.emu_start(self.entry | 1, END)

    # ---- ADC + DMA ----
    def timer(self, u, acc, addr, size, val, d):
        if val & 1 and self.tim is None:
            self.tim = self.T; self.filled = 0
        elif not val & 1:
            self.tim = None

    def cndtr(self, u, acc, addr, size, val, d):
        if self.tim is None:
            return
        k = (self.T - self.tim) // 5000
        base = struct.unpack("<I", u.mem_read(0x40020014, 4))[0]
        for i in range(max(self.filled, k - 1024), k):
            s = self.adc(self.tim + i * 5000)
            u.mem_write(base + 2 * (i % 1024), struct.pack("<H", s))
        self.filled = k
        u.mem_write(0x4002000C, struct.pack("<I", 1024 - k % 1024))

    # ---- USB ----
    def arrive(self):
        """The companion runs on its own clock, also while the radio is busy keying or drawing."""
        end = self.T; t = self.seen
        while t < end:
            t = min(end, t + MS // 4); self.T = t
            self.host.step(self)
            while self.inq and self.inq[0][0] <= t:
                self.ring += self.inq.pop(0)[1]
        self.T = self.seen = end

    def call(self, u, addr, size, d):
        n = self.stub.get(addr)
        if n is None:
            return
        r = [u.reg_read(x) for x in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3)]
        self.maxstack = max(self.maxstack, 0x20028000 - u.reg_read(UC_ARM_REG_SP))
        ret = 0
        if n == "cycles_48mhz":
            self.T += 1500; ret = self.T & 0xFFFFFFFF
        elif n == "ticks_ms":
            self.T += 40; ret = self.T // 480000 * 10
        elif n == "serial_read":
            self.arrive()
            if len(self.ring) >= 256:      # app_serial_read drops it all
                self.lapped += 1
                self.ring.clear()
            b = bytes(self.ring[:r[2]]); del self.ring[:r[2]]
            if b:
                u.mem_write(r[1], b); self.T += 120 * len(b)
            else: self.T += self.idle
            ret = len(b)
        elif n == "serial_write":
            b = bytes(u.mem_read(r[1], r[2]))
            self.T += 60 * 48
            self.arrive()                  # the companion learns of it now, not earlier
            if (self.host.jam and self.T > self.host.jam or self.host.jam_key and self.on_air is not None) and self.jams:
                self.T += 50 * MS; self.jams -= 1; self.tries += 1; ret = 0      # the firmware gives up after 50 ms
            else: self.host.got(self, b); ret = 1
        elif n == "bk_write":
            self.T += 150 * 48
            self.regs[r[0]] = r[1] & 0xFFFF
            if r[0] == 0x71 and self.on_air is not None:
                self.tones.append((self.T, r[1] & 0xFFFF))
        elif n == "bk_read":
            self.T += 150 * 48; ret = self.regs.get(r[0], 0)
        elif n == "get_key":
            self.T += 19200; ret = self.key(self) if self.key else 19
        elif n == "blit_page":
            self.T += 72000 * (7 if r[0] == 8 else 1)
        elif n == "tx_state": ret = self.tx_state
        elif n == "tx_freq": ret = self.tx_freq
        elif n == "rx_freq": ret = 14580000
        elif n == "rssi_dbm": ret = -97 & 0xFFFFFFFF; self.T += 15000
        elif n == "my_call": u.mem_write(r[0], b"TEST".ljust(r[1], b"\0"))
        elif n == "cfg_load": u.mem_write(r[0], bytes([self.cfg]) * r[1])
        elif n == "cfg_save": self.cfg = u.mem_read(r[0], 1)[0]; self.saves.append(self.cfg)
        elif n == "set_af": self.T += 150 * 48; self.af = r[0]
        elif n == "audio_path": self.path = bool(r[0] & 255); self.snd.append((self.T, self.on_air is not None, self.af, self.path))
        elif n == "print_tiny": self.T += 24000
        elif n == "tx_set_params": self.T += 27 * MS; self.on_air = self.T
        elif n == "tx_tone": self.T += 50 * MS; self.tones.append((self.T, round(r[0] * 1353245 / 131072)))
        elif n == "tx_end":
            assert self.regs[0x33] == (0x9061 if self.leds == 0x9062 else self.leds), "LEDs"; self.regs[0x33] = self.leds
            self.airtime.append((self.T - self.on_air) / 48e6); self.on_air = None; self.T += 20 * MS
        elif n == "beam_get": u.mem_write(r[0], struct.pack("<II", 14580000, 60000) + b"\x07" * 36)
        elif n == "handoff": self.next_app = bytes(u.mem_read(r[0], 16)).split(b"\0")[0]; ret = int(self.next_app == b"SSTV Link")
        elif n == "vfo_stage":
            self.staged = bytes(u.mem_read(r[0], 44)); ret = int(1800000 <= struct.unpack_from("<I", self.staged)[0] <= 130000000)
        elif n == "display_clear": u.mem_write(FB, bytes(896))
        elif n == "status_clear": u.mem_write(SL, bytes(128))
        elif n == "uidivmod":
            q, m = divmod(r[0], r[1]) if r[1] else (0, r[0])
            u.reg_write(UC_ARM_REG_R1, m); ret = q
        u.reg_write(UC_ARM_REG_R0, ret)


class Host:
    """The companion: heartbeat, credit window, one packet per 2 ms."""
    def __init__(self):
        self.buf, self.frames, self.audio = b"", [], []
        self.beat = self.next = 0
        self.stream, self.sent, self.seq, self.used = None, 0, 0, None
        self.keyed = False
        self.eager = False       # as the companion before 0.5.1: does not wait for the keying
        self.done = None; self.statuses = []
        self.plan = []           # (time, frame)
        self.jam = None          # from this time on nothing gets out of the radio: the companion goes on by the clock
        self.jam_key = False     # the same from the keying on
        self.blind = True        # goes on even without the first report (companion 0.8.3)
        self.full = None
        self.line = None
        self.silent_from = None

    def send(self, R, f, delay=0.3):
        R.inq.append((R.T + int(delay * MS), f)); R.inq.sort(key=lambda x: x[0])

    def step(self, R):
        if self.silent_from and R.T > self.silent_from:
            return
        if R.T >= self.beat:
            self.beat = R.T + 400 * MS; self.send(R, frame(0x81, 0 if self.frames else 1))
        while self.plan and R.T >= self.plan[0][0]:
            self.send(R, self.plan.pop(0)[1])
        # keying takes the radio 50 ms and more, in which it does not read: wait for the first tone played
        if self.sent >= 1024 and not self.keyed and not self.eager:
            if self.full is None: self.full = R.T
            if not self.blind or R.T < self.full + 300 * MS: return
            self.keyed = True; self.used = self.last = 7; self.heard = self.full + 130 * MS     # as Radio.transmit
        if (self.jam or self.jam_key) and R.on_air is not None and self.keyed and R.T > self.heard + (self.due() + 100) * MS:   # as StreamClock.overdue
            self.used = self.played((R.T - R.on_air) / MS - 50 - 80) & 0xFFFF
        if self.stream and self.used is not None and R.T >= self.next and self.done is None:
            room = 2048 - (self.sent - self.used & 0xFFFF)
            n = min(57, room, len(self.stream) - self.sent)
            if n > 0:
                self.send(R, frame(0x85, bytes([self.seq & 255]) + self.stream[self.sent:self.sent + n]), 0.5)
                self.seq += 1; self.sent += n; self.next = R.T + 2 * MS

    def due(self):
        """ms from the last report to the next one"""
        self.played(0); at = next(x[0] for x in self.line if x[2] & 0xFFFF == self.last)
        return next((x[0] for x in self.line if x[0] > at and not x[3] and x[1] >= 4), self.line[-1][0] + self.line[-1][1]) - at

    def played(self, t):
        if self.line is None:
            self.line = []; s = self.stream; i = 0; at = 0
            while s[i]:
                n = struct.unpack_from("<H", s, i + 1)[0] if s[i] == 2 else 0; d = struct.unpack_from("<I", s, i + 3)[0] / MS
                self.line.append((at, d, i + 7, n)); at += d; i += 7 + n
        at, d, i, n = next((x for x in self.line if x[0] <= t < x[0] + x[1]), self.line[-1] if t > 0 else self.line[0])
        return int(i + n * min(1, max(0, (t - at) / d)))

    def got(self, R, b):
        assert b[:2] == b"\xa5\x5a" and b[3] == len(b) - 5 and crc8(b[2:-1]) == b[-1] and len(b) < 64, b.hex()
        t, p = b[2], b[4:-1]
        self.frames.append(t)
        if t == 1: self.hello = p
        if t == 3: self.status = p; self.statuses.append((R.T, p[13]))
        if t == 2: self.audio.append((R.T, p))
        if t == 4: self.used = p[0] | p[1] << 8; self.keyed |= self.used > 0; self.heard = R.T; self.last = self.used
        if t == 5: self.done = p[0]; self.late = p[1] | p[2] << 8; self.done_at = R.T


def jam(d, name):
    """The way out of the radio is jammed 18.4 s into the transmission and free again after it."""
    h = Host(); h.stream = (d / f"{name}.stream").read_bytes(); h.plan = [(100 * MS, frame(0x84, 1, 330 & 255, 330 >> 8))]; h.jam = 18400 * MS
    R = Radio(h, key=lambda R: 13 if R.airtime and h.done is not None and R.T > h.done_at + 200 * MS else 19)
    end = R.call
    R.jams = 1                             # one try is all the radio may make on the air
    R.run(); print(f"{name} jam: result {h.done} late {h.late} on air {R.airtime[0]:.3f} s, tries {R.tries}, lapped {R.lapped}")
    assert h.done == 0 and R.lapped == 0 and R.tries == 1 and h.late < 400 and R.airtime[0] > 38
    for blind in (False, True):
        h = Host(); h.stream = (d / f"{name}.stream").read_bytes(); h.plan = [(100 * MS, frame(0x84, 7, 330 & 255, 330 >> 8))]; h.jam_key = True; h.blind = blind
        R = Radio(h, key=lambda R: 13 if R.airtime and h.done is not None and R.T > h.done_at + 200 * MS else 19)
        R.jams = 1
        R.run(); print(f"{name} jam at the keying, {'by the clock' if blind else 'waiting for a report'}: result {h.done} after {(h.done_at - 100 * MS) / 48e6:.3f} s, sent {h.sent}, late {h.late}, on air {R.airtime[0]:.3f} s, tries {R.tries}, lapped {R.lapped}")
        assert h.done == (0 if blind else 14) and R.lapped == 0 and R.tries == 1 and h.late < 400


def quit_when(cond):
    return lambda R: 13 if cond(R) else 19


def save(path, x, rate):
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate)
        w.writeframes(array.array("h", (int(max(-1, min(1, v)) * 30000) for v in x)).tobytes())


def tx(d, name):
    h = Host(); h.stream = (d / f"{name}.stream").read_bytes()
    # the monitor switched on the way, from the companion and by the key
    h.plan = [(100 * MS, frame(0x84, 255, 330 & 255, 330 >> 8))] + [(t * 1000 * MS, frame(0x88, t & 2)) for t in range(4, 20, 2)]
    R = Radio(h, key=lambda R: 13 if h.done is not None and R.T > h.done_at + 200 * MS else 3 if R.T % (1700 * MS) < 200 * MS else 19)
    R.run()
    total = 0; i = 0; s = h.stream
    while s[i]:
        total += struct.unpack_from("<I", s, i + 3)[0]; i += 7 + (struct.unpack_from("<H", s, i + 1)[0] if s[i] == 2 else 0)
    print(f"{name} tx: result {h.done} late {h.late} writes {len(R.tones)} on air {R.airtime[0]:.3f} s, stream {total / 48e6:.3f} s, "
          f"lapped {R.lapped}, stack {R.maxstack} B")
    assert h.done == 0 and R.lapped == 0
    rate = 19200; x = array.array("f"); ph = 0.0; ev = R.tones + [(R.tones[-1][0] + 4800000, 0)]
    t0 = ev[0][0]
    for (a, c), (b, _) in zip(ev, ev[1:]):
        st = 2 * math.pi * c * 131072 / 1353245 / rate
        while len(x) * 2500 < b - t0:
            x.append(.5 * math.sin(ph)); ph += st
    save(d / f"{name}.tx.wav", x, rate)


def rx(d, name):
    with wave.open(str(d / f"{name}.tx.wav")) as w:
        a = array.array("h", w.readframes(w.getnframes()))
    adc = lambda T: 2048 + (a[T // 2500] >> 6 if T // 2500 < len(a) else 0)
    h = Host(); end = len(a) * 2500
    h.plan = [(50 * MS, frame(0x82, struct.pack("<IB", 14580350, 0))), (60 * MS, frame(0x83, 1)),
              (4000 * MS, frame(0x82, struct.pack("<IB", 14580340, 0)))]
    R = Radio(h, adc=adc, idle=30000, key=quit_when(lambda R: R.T > end)); R.run()
    x, want, gaps, bad = array.array("f"), None, 0, 0
    k = (h.audio[0][0]) // 5000
    for T, p in h.audio:
        i = p[0] | p[1] << 8
        if want is not None and i != want: gaps += 1
        want = i + 36 & 0xFFFF
        for j in range(3, 57, 3):
            v = p[j] | p[j + 1] << 8 | p[j + 2] << 16
            x.extend((((v & 4095) - 2048) / 2048, ((v >> 12) - 2048) / 2048))
    f = R.regs[0x38] | R.regs[0x39] << 16
    print(f"{name} rx: {len(h.audio)} frames, {len(x) / 9600:.2f} s of {end / 48e6:.2f} s, gaps {gaps}, tuned {f / 1e5:.5f} MHz, stack {R.maxstack} B")
    assert gaps == 0 and f == 14580340 and abs(len(x) / 9600 - end / 48e6) < .2
    save(d / f"{name}.rx.wav", x, 9600)


def guard(only=None):
    tone = bytes([1]) + struct.pack("<HI", 19616, 48000 * 100)
    def go(what, want, stream=tone * 200 + b"\0", setup=None, key=None, **kw):
        h = Host(); h.stream = stream; h.plan = [(100 * MS, frame(0x84, 255, 0, 0))]
        if setup: setup(h)
        R = Radio(h, key=lambda R: 13 if (R.T > 40000 * MS or h.done is not None and R.T > h.done_at + 600 * MS) else key(R) if key else 19, idle=20000, **kw)
        R.run()
        print(f"{what}: result {h.done}, on air {[round(a, 2) for a in R.airtime]} s"); assert h.done == want, (what, h.done, want)
        assert R.on_air is None
        return R
    def silent(h): h.silent_from = 3000 * MS
    def ab(h): h.plan.append((3000 * MS, frame(0x86)))
    def eager(h): h.eager = True; h.stream = tone * 600 + b"\0"
    def limit(h): h.plan = [(100 * MS, frame(0x84, 255, 5, 0))]
    exit_key = lambda R: 13 if 3000 * MS < R.T < 3300 * MS else 19
    cases = {
        "ISS downlink": lambda n: not go(n, 10, tx_freq=14580000).airtime,
        "TX locked": lambda n: not go(n, 1, tx_state=1).airtime,
        "nothing sent": lambda n: not go(n, 14, stream=None).airtime,
        "companion gone": lambda n: go(n, 13, setup=silent).airtime[0] < 5,
        "abort": lambda n: go(n, 12, setup=ab).airtime[0] < 3.2,
        "EXIT key": lambda n: go(n, 11, key=exit_key).airtime[0] < 3.2,
        "time limit 5 s": lambda n: go(n, 16, setup=limit).airtime[0] < 5.3,
        "stream dries up": lambda n: go(n, 14, stream=tone * 160).airtime[0] < 16.3,
        "0.5 companion, keying": lambda n: go(n, 15, setup=eager).lapped > 0,
        "LED register unreadable": lambda n: go(n, 12, setup=ab, leds=0xFFFF).airtime[0] < 3.2,
        "bad opcode": lambda n: go(n, 15, stream=tone * 160 + b"\x09").airtime[0] < 16.3,
    }
    if only:
        assert cases[only](only), only
        return
    with concurrent.futures.ProcessPoolExecutor(5) as ex:
        list(ex.map(guard, cases))


def vfo():
    for f, ok in ((14450000, True), (999999999, False)):
        h = Host(); h.plan = [(100 * MS, frame(0x83, 1)), (500 * MS, frame(0x89, struct.pack("<I", f)))]
        R = Radio(h, adc=lambda T: 2048, key=quit_when(lambda R: R.T > 2000 * MS), idle=20000); R.run()
        c = R.staged; print(f"VFO {f}: next app {R.next_app}, left after {R.T / 48e6:.2f} s, sampling {'off' if R.tim is None else 'ON'}")
        assert struct.unpack_from("<II", c) == (f, 0) and c[8:12] == bytes(4) and c[12:14] == bytes(2) and c[16 - 1] == 7
        assert R.tim is None and (R.next_app == b"SSTV Link" and R.T < 1000 * MS) == ok and (ok or R.next_app == b"")


def sound():
    tone = bytes([1]) + struct.pack("<HI", 19616, 48000 * 30)
    ms = lambda R: R.T // MS
    def at(R, t): return [s[1:] for s in R.snd if s[0] <= t * MS][-1]
    def status(h, t): return [s for T, s in h.statuses if T <= t * MS][-1]
    # never saved: silent. Then the companion, the key, the companion
    h = Host(); h.stream = tone * 200 + b"\0"
    h.plan = [(300 * MS, frame(0x88, 1)), (1500 * MS, frame(0x88, 2)), (2100 * MS, frame(0x84, 255, 0, 0)), (6500 * MS, frame(0x88, 3))]
    press = lambda R: 13 if ms(R) > 9600 else 3 if 900 < ms(R) < 1100 or 4500 < ms(R) < 4700 or 5500 < ms(R) < 5700 else 19
    R = Radio(h, key=press, idle=20000); R.run()
    print("sound", [(T // MS, *x) for T, *x in R.snd], "saved", R.saves, "late", h.late)
    assert at(R, 200) == (False, 1, False) and status(h, 290) == 0
    assert at(R, 800) == (False, 1, True) and status(h, 890) == 1, "companion on"
    assert at(R, 1400) == (False, 1, False) and status(h, 1490) == 0, "key off"
    assert at(R, 4000) == (True, 3, True), "monitor"
    assert at(R, 5000) == (True, 0, False) and at(R, 6000) == (True, 3, True), "key on the air"
    assert at(R, 7000) == (True, 3, True) and h.done == 0 and h.late == 0
    assert at(R, 9500) == (False, 1, True) and h.statuses[-1][1] == 3 and R.saves == [1, 0, 2, 0, 2, 3]
    assert (R.af, R.path) == (0, False), "left on"
    # kept from the last time; nothing written without a change
    h = Host(); R = Radio(h, key=lambda R: 13 if ms(R) > 800 else 19, idle=20000); R.cfg = 1; R.run()
    assert R.snd[0][2:] == (1, True) and h.status[13] == 1 and R.saves == []
    print("sound ok")


if __name__ == "__main__":
    if sys.argv[1] == "guard": guard(*sys.argv[2:])
    elif sys.argv[1] == "vfo": vfo()
    elif sys.argv[1] == "sound": sound()
    else: {"tx": tx, "rx": rx, "jam": jam}[sys.argv[1]](pathlib.Path(sys.argv[2]), sys.argv[3])
