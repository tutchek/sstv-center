# Architecture

## The parts

```
 radio                                         PC or Android
┌───────────────────────────┐   USB serial   ┌──────────────────────────────────────────┐
│ SSTV Link                 │ ─ audio ─────> │ core: Decoder ─> picture                  │
│ radio/sstvlink            │ ─ status ────> │ app:  Center ─> screens, gallery, log     │
│ samples audio,            │ <─ tones ───── │ core: Encoder <─ Editor                   │
│ plays tones on time       │ <─ commands ── │ core: Tracker, Doppler ─> tuning          │
└───────────────────────────┘                └──────────────────────────────────────────┘
```

The radio knows nothing of SSTV. It has 4 KiB for the whole app, so it does only what has to be exact in time: sampling the receiver at 9.6 kHz and switching the transmitted tone at the right moment. Everything else is in the companion.

| Folder | Contents |
|---|---|
| `radio/sstvlink` | The app for the radio, one C file |
| `radio/sdk` | Header and packer from the F4HWN firmware, unchanged |
| `radio/test` | An emulator that runs the built radio app, and scripts that made reference data |
| `companion/core` | Plain Kotlin without any user interface: modes, coder, decoder, protocol, orbits, ADIF, translations |
| `companion/app` | The app in Compose Multiplatform. `src/shared` is common, `src/desktopMain` and `src/androidMain` hold what differs |

`core` never calls `app`. Both PC and Android run on a JVM, so the shared code uses `java.*` freely.

## Which file does what

**core** (`companion/core/src/main/kotlin/org/sstvcenter/core`)

| File | Contents |
|---|---|
| `Mode.kt` | Timing of all modes as data, `Picture`, colour conversion |
| `Encoder.kt` | Picture to tones, tones to WAV or to the radio's stream |
| `Decoder.kt` | Sound to picture, `Reception`, the RSV |
| `Melody.kt` | Tunes hidden in pictures |
| `Radio.kt` | `SerialLink` (a port), `Wire` (frames), `Radio` (a session, including sending), `Doppler` |
| `RadioClock.kt` | Measuring and correcting the radio's clock |
| `Orbit.kt`, `Sky.kt` | SGP4, passes, locators; stars, sun, shadow of the earth |
| `BandPlan.kt` | Band plans of the three IARU regions, the reason to warn before a transmission |
| `Log.kt` | `Qso`, ADIF, answers of QRZ and eQSL |
| `Audio.kt`, `Files.kt` | WAV, resampling, decoding a whole recording |
| `Lang.kt` | `tr()`, the translations |

**app** (`companion/app/src/shared/kotlin/org/sstvcenter/app`)

| File | Contents |
|---|---|
| `Center.kt` | State and work of the app. Screens read its fields and call its functions |
| `Ui.kt` | The screens |
| `Editor.kt` | `Draft` (the picture being prepared), `Renderer`, the drawing tools |
| `Logbook.kt` | The log: file, screen, uploads |
| `Platform.kt` | What each platform must provide: port, sound, files, pictures |

`Platform` is implemented by `DesktopPlatform` (`desktopMain/Main.kt`) and `AndroidPlatform` (`androidMain/MainActivity.kt`).

## Reception, step by step

1. TIM3 in the radio starts an ADC conversion every 5000 cycles of the 48 MHz clock, DMA stores it. `streamPump()` sends 36 samples in a frame.
2. `Radio.readLoop` reads the port, `Wire.Parser` finds the frames, `Radio.audio` turns them into samples and fills lost ones with silence, so that time holds.
3. `Center.heard` queues the samples. The thread "decode" gives them to `Decoder.push`.
4. `Decoder` reports the start, new lines and the end. `Center` changes its state, Compose redraws the screen.
5. At the end the picture is saved as PNG and appears in the gallery.

## Transmission, step by step

1. `TxScreen` has the `Renderer` draw the photo and the items of the `Draft` into a picture of the mode's size.
2. `Center.send` starts the thread "transmit". `Encoder.encode` makes tones, `Encoder.stream` the bytes for the radio.
3. `Radio.transmit` sends TXBEGIN and then the stream, as fast as the radio plays it. `TxClock` corrects the durations not sent yet.
4. In the radio, `transmit()` keys up once 1024 bytes are in and plays the tones.
5. TXDONE says how it ended. `Center.send` writes a line to `vysilani.log`, and after a 73 the contact to the log.

## Threads

| Thread | Does | Mind |
|---|---|---|
| UI | Compose | Must not wait for the radio or the network |
| `radio-read` | Reads the port, calls `Radio.Listener` | Short work only, else sound piles up |
| `radio-beat` | A frame every 400 ms, so that the radio knows we live | |
| `decode` | Everything that touches the `Decoder` | Put work into `Center.audio` |
| `connect` | Looks for the radio, lets go of a dead one | |
| `track` | Satellite position and Doppler, twice a second | |
| `work` | Downloads, passes, files, commands to the radio, one after another | |
| `transmit` | Exists during a transmission | |
| `upload` | Exists during an upload to QRZ or eQSL | |
| `sound` | Exists during the sound test | |

State shown on the screen is `mutableStateOf` in `Center`, `Draft` or `Logbook`. It may be written from any thread. The threads are started in the `init` block at the end of `Center`.
