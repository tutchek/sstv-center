# Third-party code and data

## In this repository

| What | Where | Licence |
|---|---|---|
| Header files and packer from the [F4HWN firmware](https://github.com/armel/uv-k1-k5v3-firmware-custom) | `radio/sdk` | Apache 2.0, `radio/sdk/LICENSE` |
| Set-up of the timer, DMA and ADC after [KScope-PC](https://github.com/dobrishinov/uvk1-kscope) | `radio/sstvlink/sstvlink_app.c` | Apache 2.0 |
| Stars and constellation lines from [d3-celestial](https://github.com/ofrohn/d3-celestial) | `companion/core/src/main/resources/org/sstvcenter/core/sky.txt` | BSD 3-Clause, `sky-LICENSE.txt` next to it |
| Gradle wrapper | `companion/gradle`, `companion/gradlew*` | Apache 2.0 |

## Downloaded by the build and part of the built apps

| Library | Used in | Licence |
|---|---|---|
| Kotlin, Compose Multiplatform, AndroidX | both | Apache 2.0 |
| [jSerialComm](https://github.com/Fazecast/jSerialComm) | PC | Apache 2.0 or LGPL 3 |
| [JOrbis](http://www.jcraft.com/jorbis/), [JLayer](http://www.javazoom.net/javalayer/javalayer.html) | PC | LGPL |
| [Concentus](https://github.com/lostromb/concentus) | PC | BSD style, see the project |
| Java runtime (OpenJDK) | PC | GPL 2 with Classpath Exception |

Orbital elements are downloaded from [CelesTrak](https://celestrak.org) while the app runs.
