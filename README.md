# SSTV Center

Receive and send SSTV pictures with a Quansheng UV-K5(8) V3 / UV-K1 over its built-in USB-C port. A companion app runs on a PC (Windows) or an Android tablet or phone, a small app runs on the radio.

[Česky](README.cs.md)

- Robot 36 and 72, PD50 to PD290, Martin M1 and M2, Scottie S1, S2 and DX
- a drawing editor with templates for a contact, a measured RSV, a log with ADIF export and upload to QRZ and eQSL
- passes of the ISS on a star map, Doppler correction on reception
- warnings by the band plans of IARU Regions 1, 2 and 3
- the app speaks English and Czech

> [!IMPORTANT]
> **Transmitting needs an amateur radio licence**, and only frequencies, modes and power allowed by the law of your country may be used. You are responsible for what you transmit. The app warns when a frequency does not fit the IARU band plan, but a band plan is not the law, and no warning does not mean a permission. Receiving is not affected by the warnings.

## What you need

- A UV-K5(8) V3 or UV-K1 with the [F4HWN Fusion firmware v8.0.0](https://github.com/armel/uv-k1-k5v3-firmware-custom) (app API level 5) and a USB-C data cable.
- To transmit, an amateur radio licence.

## Use

1. Install `radio/build/SSTVLink.app` on the radio with [UV Studio](https://armel.github.io/uvstudio/) (Apps) and start **SSTV Link** on it.
2. Connect the cable and start SSTV Center. It finds the port by itself; the port must not be open in UV Studio, K5Viewer or CHIRP.
3. Set the frequency on the tab Receive or Send. For the ISS enter your locator in Settings and switch on Doppler correction on the tab Passes.
4. Enter your callsign in Settings before the first contact.
5. Outside Europe, Africa, the Middle East and the former USSR choose your region in **Settings → Band plan**. The app asks before it changes, and tells when your locator lies elsewhere.

When the frequency does not fit the band plan, the app says why and sends only after you confirm that you may transmit there. **The radio is made for 2 m and 70 cm.** On the bands below them it has no fitting output filter and transmits strong harmonics too, so do not transmit there without an external filter.

On the radio, `3` switches the speaker (while transmitting: the monitor) and `EXIT` stops a transmission or leaves the app. PTT does nothing.

A transmission stops by itself when the companion falls silent for 1.5 s, the data run out or 330 s pass. The radio refuses to transmit within 10 kHz of 145.800 MHz, the downlink of the ISS.

**Higher power can break the USB connection**, because the cable picks up the radio's own signal. Start with a low power (L1). A ferrite core with three turns of the USB cable, a short shielded cable and an antenna farther away help. In one test level M worked only with the ferrite, and H did not finish even with it.

### Without a radio

To try it without a radio, switch on **Settings → Sound test** on two devices side by side and send pictures through the air as sound.

### Contacts

Click **Reply** at a received picture: the app takes over its mode, puts a small copy into your reply and fills in the callsigns and the report. The tab Send has templates for a CQ, a reply, a report and a 73, and tools to draw, write and erase. The picture can also hide a melody that sounds while it is sent.

**RSV** is measured while receiving from the radio, and shown in the app and on the radio's display. It is an estimate and can be overwritten.

**Log:** a contact is entered when you send the 73, or by hand. It can be edited, saved or shared as ADIF and, after you confirm it, uploaded to QRZ and eQSL. QRZ needs a subscription for that. The login is stored **unencrypted** in `prihlaseni.properties`. Later changes of a contact are not uploaded.

### Passes

The tab Passes lists the passes for 7 days. Click one to see its path among the stars, with times, directions and the frequency to receive on. The Doppler correction tunes only the receiver.

### Recordings and files

**Open a recording** on the tab Receive reads WAV, OGG Vorbis, Opus and MP3 on a PC, and whatever the device can play on Android. Received pictures are saved by themselves; on a PC they are in `SSTV Center` in your home folder.

## Build

The PC and Android apps need JDK 21 and the Android SDK 36 (its path in `companion/local.properties` or `ANDROID_HOME`):

```
cd companion
./gradlew :app:createDistributable   # dist/<version>/main/app/SSTV Center
./gradlew :app:assembleDebug         # companion/app/build/outputs/apk/debug/app-debug.apk
```

The radio app needs Python 3 and `arm-none-eabi-gcc`:

```
python radio/build.py                # radio/build/SSTVLink.app
```

## For programmers

| Document | What is in it |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Start here: the parts, which file does what, how data flow, threads |
| [docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md) | Decoding, timing, the radio's clock, flow control, RSV |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | The format between the radio and the companion |
| [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) | Tests, tools, releases, logs, and where to change what |

## Licence

Apache License 2.0, see [LICENSE](LICENSE). Code and data of others are listed in [THIRD_PARTY.md](THIRD_PARTY.md).
