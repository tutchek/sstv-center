# SSTV Center

[English](README.md)

Příjem a vysílání SSTV s Quansheng UV-K5(8) V3 / UV-K1 přes vestavěné USB-C, s aplikací pro PC a Android.

> [!IMPORTANT]
> **K vysílání je nutná radioamatérská licence** a vysílat se smí jen na kmitočtech, druhy provozu a výkonem, které dovolují předpisy vaší země. Za své vysílání odpovídáte vy. Aplikace varuje, když kmitočet neodpovídá bandplánu IARU, ten ale předpisy nenahrazuje a chybějící varování není povolení. Příjmu se varování netýkají.

| Část | Co dělá |
|---|---|
| `radio/` | **SSTV Link**, overlay aplikace pro F4HWN Fusion v8.0.0 (API level 5). Posílá zvuk přijímače po USB, ladí podle Dopplera a při vysílání přesně časuje tóny. |
| `companion/core` | SSTV kodér a dekodér, výpočet dráhy (SGP4), protokol. Čistý Kotlin/JVM. |
| `companion/app` | Aplikace pro PC a Android (Compose Multiplatform). |
| `docs/PROTOCOL.md` | Formát dat mezi rádiem a aplikací. |

Režimy: Robot 36 a 72, PD50, 90, 120, 160, 180, 240 a 290, Martin M1 a M2, Scottie S1, S2 a DX.

## Použití

1. Do rádia s F4HWN Fusion v8.0.0 nahrajte `radio/build/SSTVLink.app` v [UV Studiu](https://armel.github.io/uvstudio/) (Apps).
2. Na rádiu spusťte aplikaci **SSTV Link**.
3. Rádio připojte USB-C kabelem a spusťte SSTV Center. Port najde sama. Musí být volný, takže zavřete UV Studio, K5Viewer i CHIRP.
4. V poli **Kmitočet** na kartě Příjem nebo Vysílání nastavte kmitočet. Když rádio ještě není připojené, nastaví se po připojení. Nabídka obsahuje SSTV kmitočty podle [bandplánu IARU R1](https://www.iaru-r1.org/wp-content/uploads/2026/02/VHF_Handbook_V10_03_final.pdf) (144,500 a 433,400 MHz), volací kmitočty FM, ISS a vlastní hodnotu. VFO přejde na simplex FM bez subtónu a SSTV Link se přitom na rádiu sám restartuje.
5. Jazyk aplikace (čeština, angličtina) se řídí systémem a dá se změnit v Nastavení.
6. Pro ISS zadejte v Nastavení lokátor a v Přeletech zapněte korekci Dopplera.

Na rádiu: `3` zapíná reproduktor (při vysílání příposlech vysílaných tónů), `EXIT` zastaví vysílání nebo aplikaci ukončí. PTT aplikace ignoruje.

### Bandplán

V **Nastavení → Bandplán** je výchozí Region 1 (Evropa, Afrika, Blízký východ, bývalý SSSR). Regiony 2 a 3 jdou zvolit až po potvrzení a aplikace upozorní, když váš lokátor leží jinde. Když se kmitočet do bandplánu nehodí, aplikace napíše proč a vysílá až po potvrzení, že tam vysílat smíte.

**Vysílačka je stavěná na 2 m a 70 cm.** Na nižších pásmech nemá vhodný výstupní filtr a vysílá i silné harmonické, bez vnějšího filtru tam proto nevysílejte.

### Spojení

U přijatého obrázku klepněte na **Odpovědět**. Aplikace převezme jeho kódování, vloží ho zmenšený do odpovědi a doplní značky a report. Výzva CQ a Odpověď obsahují také lokátor a jméno operátora, pokud je v Nastavení vyplníte. Na kartě Vysílání jsou šablony Výzva CQ, Odpověď, Report a 73 a nástroje posun, pero, čára, rámeček, plocha, text a guma, s kroky Zpět a Znovu. Kódování obrazu se volí nahoře.

### RSV

Při příjmu z rádia aplikace měří report: R podle zachycených řádků, S podle síly signálu z rádia (S9 = −93 dBm, pod 30 MHz −73 dBm) a V podle šumu v obrazu. Ukazuje ho na kartě Příjem i na displeji rádia. **Odpovědět** ho vloží do odpovědi, na kartě Vysílání ho vloží tlačítko **Použít změřené RSV**. Je to odhad a dá se přepsat.

### Deník

Spojení se zapíše samo, když se protistanici odvysílá šablona 73, nebo ručně tlačítkem **Zapsat do deníku**. Na kartě **Deník** jde spojení upravit, smazat, stáhnout či sdílet v ADIF a po potvrzení odeslat na QRZ a eQSL. Přihlášení se zadává v Nastavení a ukládá se nezašifrované do zvláštního souboru `prihlaseni.properties`. Zápis na QRZ přes API vyžaduje předplatné. Úprava nebo smazání už odeslaného spojení se na QRZ ani eQSL nepřenáší.

### Melodie v obrázku

**Skrýt melodii** na kartě Vysílání vloží do obrázku pruh, který při vysílání zahraje Rolničky, Tichou noc, Korobejniki nebo Ódu na radost. Pruh jde posouvat nahoru a dolů a je vždy nad ostatními prvky. Tón se může změnit jen s novým řádkem, takže režimy s dlouhým řádkem (PD290, Martin M1, Scottie DX) hrají pomalu.

### Záznamy

**Otevřít záznam** na kartě Příjem čte na PC WAV, OGG Vorbis, Opus a MP3, na Androidu vše, co umí přehrát telefon.

### Test zvukem, bez rádia

1. SSTV Center spusťte na dvou zařízeních vedle sebe, nebo na jednom počítači dvakrát. Druhé okno má vlastní složku `SSTV Center 2`.
2. Na obou zapněte **Nastavení → Test zvukem**.
3. Na jednom dejte na kartě Vysílání **Vyslat zvukem**, druhé obrázek přijme a může odpovědět.

Aplikace při vlastním vysílání neposlouchá, stejně jako rádio. Když příjem zlobí, vypněte ve Windows u mikrofonu vylepšení zvuku a potlačení šumu, protože SSTV berou jako šum.

Obrázky se ukládají samy. Na PC jsou ve složce `SSTV Center` v domovském adresáři.

Vysílání se zastaví samo, když se aplikace na 1,5 s odmlčí, dojdou data nebo uplyne 330 s. Na 145,800 MHz (±10 kHz), kde vysílá ISS, rádio vysílat odmítne.

### Hodiny rádia

Hodiny v rádiu mohou jít o desetiny procenta jinak a obrázek by pak byl u protistanice zkosený. SSTV Center jejich odchylku při příjmu samo měří (první měření trvá asi 20 s), pamatuje si ji a délky tónů podle ní upraví. Při vysílání jdou hodiny ještě o něco jinak, proto je aplikace měří i během něj a délky řádků průběžně dolaďuje. Pro začátek dalšího obrázku si rozdíl pro každý výkon pamatuje. Hodnota je v Nastavení. Průběh každého vysílání se zapisuje do `vysilani.log` ve složce aplikace.

### Přelety

Karta Přelety počítá přelety na 7 dní. Klepnutím na přelet se ukáže jeho dráha na hvězdné mapě s časy po minutách, směr a kmitočet příjmu při východu, nejvýš a při západu. Žlutá část dráhy je vidět okem. Mapa je pohled vzhůru, východ je tedy vlevo.

Korekce Dopplera přelaďuje jen přijímač. VFO a kmitočet vysílání zůstávají.

## Sestavení

Rádio (`scoop install extras/gcc-arm-none-eabi`, Python 3):

```
python radio/build.py
```

PC a Android (JDK 21, Android SDK 36):

```
cd companion
./gradlew :app:createDistributable     # ../dist/<verze>/main/app/SSTV Center
./gradlew :app:assembleDebug           # app/build/outputs/apk/debug/app-debug.apk
```

## Testy

```
cd companion && ./gradlew :core:test :app:desktopTest
radio/.venv/Scripts/python radio/test/emu.py guard
```

- `SSTV_WAV=zaznam.wav SSTV_OUT=slozka ./gradlew :core:test --rerun --tests '*RecordingTool'` dekóduje záznam do PNG.
- `radio/test/emu.py` spouští přeloženou aplikaci pro rádio v emulátoru (`pip install unicorn pyelftools sgp4` do `radio/.venv`). Popis je v hlavičce souboru.

## Pro programátory

Popis zdrojových kódů je anglicky, začněte v [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Licence

Apache License 2.0, viz [LICENSE](LICENSE). Cizí kód a data uvádí [THIRD_PARTY.md](THIRD_PARTY.md).

Hvězdy a obrazce souhvězdí jsou z [d3-celestial](https://github.com/ofrohn/d3-celestial) (BSD, text je vedle dat v `sky-LICENSE.txt`).

`radio/sdk` pochází z [firmwaru F4HWN](https://github.com/armel/uv-k1-k5v3-firmware-custom) (Apache 2.0). Vzorkování přes TIM3 a DMA vychází z [KScope-PC](https://github.com/dobrishinov/uvk1-kscope) (Apache 2.0).
