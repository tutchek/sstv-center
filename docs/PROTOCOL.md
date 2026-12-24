# SSTV Link wire format (version 1)

USB CDC serial port of the radio (VID `36B7`), DTR set. The radio only answers while the **SSTV Link** app runs.

```
A5 5A | type | len (0..58) | payload | crc8 (poly 07, init 0, over type..payload)
```

Integers are little-endian. Frequencies are in units of 10 Hz.

## Radio to companion

| Type | Name | Payload |
|---|---|---|
| 01 | HELLO | u8 protocol, u8 major, u8 minor, u8 API level, u32 RX frequency, u32 TX frequency, u8 TX state, u16 tone write time in µs, u16 TX buffer size, char[11] MyCall |
| 02 | AUDIO | u16 index of the first sample, u8 1 = does not follow the previous frame, 36 samples of 12 bits (3 bytes hold 2, low bits first), 9600 Hz, middle 2048 |
| 03 | STATUS | every 250 ms: u8 state (0 idle, 1 streaming, 2 TX), i16 RSSI in dBm, u32 RX frequency, u32 TX frequency, u8 TX state, u8 count of audio losses, u8 speaker (bit 0 on reception, bit 1 on transmission; since 0.5) |
| 04 | CREDIT | u16 bytes of the tone stream played (mod 65536), u16 pixels skipped because they came late |
| 05 | TXDONE | u8 result, u16 pixels skipped |

The TX state is 0 when the radio may transmit. TXDONE results:

| Code | Meaning |
|---|---|
| 0 | sent |
| 1, 2, 3 | refused by the firmware: TX locked or VFO not in FM, battery low, voltage high |
| 10 | refused: TX frequency within 10 kHz of 145.800 MHz, the ISS downlink |
| 11 | EXIT pressed on the radio |
| 12 | ABORT received |
| 13 | no frame from the companion for 1.5 s |
| 14 | the tone stream ran dry |
| 15 | bad stream: lost frame, wrong CRC, unknown opcode |
| 16 | time limit reached |

## Companion to radio

| Type | Name | Payload |
|---|---|---|
| 81 | PING | u8 1 = answer with HELLO. Send any frame at least once a second; after 3 s of silence the radio stops streaming |
| 82 | TUNE | u32 RX frequency (0: back to the VFO), u8 bandwidth (0 wide, 1 narrow, 2 narrower) |
| 83 | STREAM | u8 audio on / off |
| 84 | TXBEGIN | u8 power 0..7 (255: the VFO's), u16 time limit in s (0, or more than 330: 330) |
| 85 | TXDATA | u8 sequence number, up to 57 bytes of the tone stream |
| 86 | ABORT | |
| 87 | INFO | u8 percentage, up to 17 ASCII characters for the radio's screen |
| 88 | SPEAKER | u8 bit 0 speaker on reception, bit 1 on transmission. The radio keeps both, also between runs; its key 3 changes the one that applies |
| 89 | VFO | u32 frequency. Sets the VFO to simplex FM without tones. The app starts again, so the state in STATUS goes to 0 and the companion has to send STREAM again. A frequency the radio cannot take changes nothing |

## Tone stream

| Opcode | Fields | |
|---|---|---|
| 00 | | end |
| 01 | u16 tone, u32 duration | tone = round(Hz × 1353245 / 131072), the BK4829 REG_71 code |
| 02 | u16 count, u32 duration, count bytes | a picture scan: levels 0..255 (1500..2300 Hz) spread evenly over the duration |

Durations are in cycles of the radio's 48 MHz clock, which can be some 0.1 % off. The audio samples are numbered by the
same clock, so the companion measures the error from them and stretches the durations. They follow one absolute clock, so errors do not add up.

Transmitting: TXBEGIN, wait for CREDIT, then send TXDATA so that at most `TX buffer size` bytes are sent and not yet
played. The radio's USB buffer holds 256 bytes, so leave 2 ms between frames. It keys up once 1024 bytes are in, so a
stream has to be longer than that. Keying takes about 80 ms, in which the radio does not read USB: after the first 1024
bytes send nothing more until a CREDIT says that some were played.

RF can jam USB from the radio alone. The radio then stops sending CREDIT for the rest of the transmission after the first
write that fails (since 0.8). The companion can go on by the clock, a little behind it. Even the first
report may be lost: when none came 300 ms after the first 1024 bytes, reckon that the first tone started 130 ms after them.
