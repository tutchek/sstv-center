# How it works inside

## SSTV in short

A picture is sent line by line as a tone whose frequency is the brightness: 1500 Hz black, 2300 Hz white. Each line, or pair of lines, starts with a sync at 1200 Hz. A header (VIS) at the start names the mode. The Robot and PD modes send brightness and two colour differences, Martin and Scottie send green, blue and red.

`Mode.kt` describes a mode as a list of segments between two syncs. Both the encoder and the decoder read that list.

## Decoder

1. **Mixing down.** The sound is multiplied by 1900 Hz and filtered to ±1000 Hz. The result, a complex baseband, is kept for the whole picture.
2. **Finding the start.** `scanVis` looks for the header. `scanSync` finds a picture that is already running, by syncs that repeat with the period of a known mode over 8 lines. That is usual with the ISS, when a pass begins in the middle of a picture.
3. **Following the lines.** For each period, `find` looks for the sync near the place where it is expected. `fit` puts a straight line through all syncs found so far (weighted least squares, outliers dropped). Its slope is the sender's clock, so slant is corrected on the way.
4. **Pixels.** The value of a pixel is the energy-weighted mean frequency over its time. The noisier the signal, the longer the averaging.
5. **Drawing again.** At the end the clock is known best. The whole picture is drawn once more from the baseband kept.

## Sending on time

A picture is only straight when every line takes exactly as long as it should. USB cannot keep such time, so the companion sends the tones in advance and the radio plays them by its own 48 MHz counter. Each tone is due at the previous time plus its duration, never at "now" plus it, so delays do not add up.

A tone change costs the radio some 80 to 150 µs. The radio measures it at the start and `Encoder.columnsFor` lowers the number of pixels in a line accordingly.

### Flow control

The radio has a 2048 byte buffer for the tones, about half a second. It reports how many bytes it has played (CREDIT), and the companion fills up the rest. Two traps:

- The radio's USB ring holds 256 bytes and the firmware drops **all** of it when it runs over. So 2 ms pass between frames.
- Keying up takes about 80 ms, in which the radio does not read USB. So the companion stops at 1024 bytes and waits for the first report.

### When the transmitter disturbs USB

The USB cable picks up the radio's own signal. At higher power the direction from the radio to the companion fails first. Then:

- the radio notices one failed write and stops reporting until the end of the transmission (`g.deaf`), because each failed write costs 50 ms;
- the companion notices that a report is overdue and goes on by the clock (`TxClock.overdue`), a little behind the radio, so as not to overfill its buffer;
- if even the first report is lost, it reckons that the radio started 130 ms after the first 1024 bytes;
- the result is then `UNSURE`: "Sent, but the radio did not confirm it". The port is closed and opened again.

If the other direction fails too, nothing can be done in software: the buffer runs dry in half a second.

## The clock

The radio's clock is off by about 0.1 %, and by about as much again while it transmits. Without a correction the picture is slanted: 1000 ppm move the last line of a Robot 36 picture by 36 ms, a quarter of a line.

1. **On reception** the audio samples are numbered by the same clock. `RadioClock` compares their count with the computer's time. USB only ever delays, so the least delay in each second is taken. About 20 s are enough.
2. **The shift on the air** is learned from each transmission for each power (`clock.tx.<power>`).
3. **During a transmission** `TxClock` measures the clock again from the CREDIT reports and corrects the durations not sent yet. It holds the lines where they are instead of making up for the whole error at once, as that would bend the picture.

On the first radio tried, the slant went from +1925 ppm without any correction to −4 ppm.

## RSV

Measured on live reception from the radio only (`Reception.rsv` in `Decoder.kt`):

- **R**: share of the lines whose sync was found, lowered when the picture is very noisy.
- **S**: median of the radio's RSSI during the picture. S9 is −93 dBm above 30 MHz and −73 dBm below, 6 dB a step.
- **V**: noise in the picture. An SSTV signal has a constant envelope, so what remains of its variation after subtracting the dependence on frequency is noise. The limits (0.004, 0.013, 0.035, 0.08) come from simulations in `RsvTest` and are nearly the same in all modes.

## Satellites

Orbital elements come from CelesTrak, at most every 12 hours by themselves. `Sgp4` computes the position, `Tracker` the direction, range and range rate. `Doppler` retunes the receiver in steps of 100 Hz. It writes the frequency straight to the receiver chip, so the VFO and the transmit frequency do not move.
