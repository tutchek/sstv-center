# Development

## Tools

| For | You need |
|---|---|
| Companion | JDK 21, Android SDK 36. Gradle downloads the rest |
| Radio app | Python 3, `arm-none-eabi-gcc` (Windows: `scoop install extras/gcc-arm-none-eabi`) |
| Radio emulator | `python -m venv radio/.venv`, then `pip install unicorn pyelftools sgp4` in it |

## Tests

```
cd companion
./gradlew :core:test :app:desktopTest
./gradlew :core:test --tests '*RsvTest'          # only one class
```

| Test | Checks |
|---|---|
| `CodecTest` | Every mode there and back, with noise, slant and a late start; the clock measurement |
| `MelodyTest`, `RsvTest`, `LogTest`, `LangTest`, `BandPlanTest` | Tunes, report, ADIF and services, translations, band plans |
| `OrbitTest`, `SkyTest` | Against python `sgp4` and Skyfield (`radio/test/*_ref.py`) |
| `AppTest` | The whole app with a simulated radio (`FakeRadio`), including lost reports, and two apps that hear each other |

`AppTest` runs in real time and takes about 2.5 minutes. It saves screenshots to `companion/app/build/shots`.

The radio app is tested in an emulator, as built. Stream files come from the companion:

```
python radio/build.py
SSTV_EMU=/some/folder ./gradlew :core:test --rerun --tests '*StreamTool'      # in companion/
radio/.venv/Scripts/python radio/test/emu.py tx /some/folder "Robot 36"       # also: rx, jam
radio/.venv/Scripts/python radio/test/emu.py guard                            # also: sound, vfo
```

Run `StreamTool` again afterwards and it decodes what the emulated radio sent.

A recording of a real signal is decoded to PNG by:

```
SSTV_WAV=recording.wav SSTV_OUT=folder ./gradlew :core:test --rerun --tests '*RecordingTool'
```

## Where to change what

| I want to | Go to |
|---|---|
| Add an SSTV mode | `Mode.ALL`. `CodecTest` takes it in by itself |
| Change a text | The English text in the code and its line in `core/src/main/resources/org/sstvcenter/core/lang-cs.txt` |
| Add a language | A copy of `lang-cs.txt` as `lang-xx.txt` and a line in `Lang.names`. `LangTest` tells what is missing |
| Change the contact templates | `Draft.template` in `Editor.kt` |
| Add frequencies to the menu, change a band plan | `Region` in `BandPlan.kt`. `BandPlanTest` checks that offered frequencies pass |
| Add a screen | `Tab` and `App` in `Ui.kt` |
| Add a field to the log | `Qso`, `Adif.record`, `Adif.qso` in `Log.kt`, then `QsoDialog` in `Logbook.kt` |
| Add a command for the radio | `docs/PROTOCOL.md`, `Wire` and `Radio` in `Radio.kt`, `handle()` in `sstvlink_app.c` |
| Use another radio or port | A `SerialLink`, returned by `Platform.openRadio` |

New texts for the user go through `tr("...")`, with `%s` and `%d` for values. Texts in enums stand there in English and are translated by their `label` or `text`.

## The radio app

- It has to fit in 4096 bytes. `build.py` prints the size.
- It is linked to the fixed address 0x20000280 of firmware v8.0.0. Another firmware version may need another address (`VMA` in `build.py`).
- It talks to the firmware only through `app_api_t` (`radio/sdk/app_api.h`) and a few registers of the timer, DMA and ADC, which it puts back.
- Register 0x33 of the radio chip switches the red LED, but also the power amplifier. It is written only when it reads as expected.

## Files of the app

On a PC in `~/SSTV Center` (or `SSTV_CENTER_DIR`; a second running copy uses `SSTV Center 2`), on Android in the app's own external folder. The names are Czech for historical reasons.

| File | Contents |
|---|---|
| `settings.properties` | Settings, see below |
| `obrazky/`, `zaznamy/` | Received pictures, sound recordings |
| `denik.adi`, `denik/` | The log, ADIF exports |
| `prihlaseni.properties` | QRZ key and eQSL password, **not encrypted**. On Android in the internal folder. Never share it |
| `vysilani.log` | One line for each transmission |
| `tle-<number>.txt` | Orbital elements |

Settings: `lang`, `region` (1, 2 or 3), `call`, `op` (operator's name), `qth` (latitude, longitude, altitude), `tx.mode`, `tx.power` (1 to 7, empty: as the VFO), `doppler`, `sat.name`, `sat.id`, `sat.hz`, `sound.in`, `sound.out`, `clock.ppm`, `clock.tx`, `clock.tx.<power>`.

## Reading vysilani.log

```
2026-12-25_00-15-12 app 0.8.4 link 0.8 Robot 36 144500000 Hz power H write 81 us clock -870 ppm corrected -1510 ppm: LOST after 27579 ms, sent 89421 of 125379 B, played 22258, keyed true, late 0, reports stopped, ...
```

- `clock`: error measured on reception, `corrected`: what was reckoned with, `clock on air`: measured during this transmission.
- `LOST`: the result, a `Radio.TxResult`. `OK` and `UNSURE` mean that the whole picture went out.
- `played`: bytes the radio has played, modulo 65536. `late`: pixels skipped because they came late.
- `keyed false`: no report came after keying up.
- `reports stopped`: the companion went on by the clock.
- `last lines`: how late the last lines were against true time.

## A release

1. Raise `appVersion` and `versionCode` in `companion/app/build.gradle.kts`. The version is shown in Settings and goes into the log.
2. If the radio app changed, raise `VER` in `radio/build.py` and build it. The two versions are independent.
3. Run all tests, then `:app:createDistributable` and `:app:assembleDebug`. Each version gets its own folder in `dist/`, so a running one is not overwritten.
4. Attach the packed PC folder, the APK and `SSTVLink.app` to a GitHub release. `dist/` is not in the repository.

The APK is signed with the debug key of the computer that built it. Android installs an update only over an app signed with the same key.
