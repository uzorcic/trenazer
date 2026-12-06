# Trenažer

Zelo preprosta Android aplikacija (slovenski vmesnik, ležeči način) za trening na pametnem trenažerju
**Elite Suito-T** prek Bluetooth LE (FTMS, način ERG) in z neobveznim BLE merilnikom srčnega utripa.

- Android 5.0+ (minSdk 21, targetSdk 28), nativni Kotlin, brez knjižnic (APK ≈ 60 KB).
- Brez računov, brez oblaka.

## Namestitev
Prenesi `trenazer-X.Y.Z.apk` z [Releases](https://github.com/uzorcic/trenazer/releases), na telefonu dovoli
nameščanje iz neznanih virov in ga odpri (ali `adb install -r trenazer-X.Y.Z.apk`). Senzorje poveži v aplikaciji
(gumb **Poišči**), ne v Bluetooth meniju sistema. APK je podpisan z razvojnim (debug) ključem.

## Gradnja
Potrebno: JDK 17 in Android SDK (platform 34, build-tools 34). `./gradlew testDebugUnitTest assembleRelease`
→ `app/build/outputs/apk/release/app-release.apk`.

## Uporaba
1. **Poišči** trenažer (pedaliraj, da se zbudi) in po želji merilnik utripa. Napravi se zapomnita in samodejno
   povežeta (tudi po izpadu).
2. Nastavi **FTP** (W) in **max. utrip**, izberi **trajanje** (15–120 min) in **intenzivnost** (Lahka/Zmerna/Težka)
   ali – če je merilnik utripa povezan – **srčno cono** Z1–Z5.
3. **Začni trening.** Aplikacija nastavlja moč trenažerja (ERG) po načrtu in predpisuje kadenco.
   Vodoravni indikator kaže odstopanje kadence: levo (−) prepočasi, desno (+) prehitro; zeleno = v predpisanem
   območju (±3 rpm), rumeno ≤ 8 rpm, rdeče več. Na začetnem zaslonu graf kaže samo načrtovano intenziteto.
   Med treningom sta na telefonu v eni vrsti načrt ter zglajena kadenca (belo) in utrip (rdeče, skala desno);
   na tablici (najkrajša stran zaslona ≥ 600 dp) sta grafa v dveh vrstah. Gumbi so vedno nad grafom.

## Struktura treningov
**Ogrevanje** se prilagaja dolžini in intenzivnosti: osnova 7 min (Lahka, Z1–Z2), Zmerna / Z3–Z4 9 min,
Težka / Z5 11 min (s 3 pospeški 15 s @ 105 %), treningi < 30 min 5 min, treningi ≥ 90 min +2 min.
Struktura: postopni dvig 45→62 % FTP (85–90 rpm), stalni blok 65 %, 1 min hitrega vrtenja (100–110),
zadnja minuta blizu glavne moči (68 / 80 / 85 %). Med ogrevanjem sta na zaslonu gumba **+1 min** (podaljša zadnji
ogrevalni blok) in **Končaj ogrevanje** (takoj na glavni del); glavni del se ne krajša, graf in skupni čas se posodobita.
Na koncu **ohlajanje** 5 min (3 min pri treningih < 25 min) 55→40 %.
- **Lahka:** vzdržljivost 66–70 % FTP @ 85–95; izmenično bloki nizke kadence (70–75 rpm) in 1-min hitro vrtenje (100–110).
- **Zmerna:** 2 min tempo, nato bloki 8 min sweet spot 89 % @ 85–95 (vsak 3. blok moč pri nizki kadenci 85 % @ 65–75)
  s 4 min počitka @ 55 %; ostanek tempo 80 %.
- **Težka:** priprava 75 %, nato do 6× 4 min @ 106 % @ 90–100 / 4 min @ 50 %; pri daljših še 10× 30/30 s @ 120 %.
  Kratki treningi (glavni del < 16 min): 30/30 s @ 115 %.
- **Srčna cona:** ogrevanje po coni (glej zgoraj), glavni del uravnava moč (počasen regulator), vsakih ~10 min 1 min hitrega vrtenja.

## Regulacija
- **Srčna cona:** cilj = sredina cone. Integralni regulator: dP/dt = 0,06 W/s na 1 utrip napake, omejeno na
  ±0,5 W/s (5 W/10 s); znotraj cone ×0,3 (mrtvo območje); > 5 utripov nad cono do −2 W/s.
  Meje 35–125 % FTP. Brez signala utripa moč obstane.
- **Pomoč pri kadenci:** v ERG je pri prenizki kadenci upor zelo velik. Če je kadenca > 8 rpm pod območjem dlje kot 8 s,
  aplikacija zniža moč za 1 %/s do največ −10 %; ko je kadenca spet v območju, se moč vrne (0,5 %/s).
  Previsoka kadenca moči ne spreminja.

## Zmogljivost
Branje BLE poteka na lastni niti brez alokacij; zaslon se osvežuje 4×/s, besedilo samo ob spremembi;
graf je v strojni plasti in se izriše le, ko se kaj spremeni (≈1×/s), meritve se dodajajo inkrementalno.

## Razvoj
```
./gradlew testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
# skriti demo (simulirani senzorji): dolg pritisk na naslov "Trenažer" ali
adb shell am start -n si.uzorcic.trenazer/.ui.MainActivity -e demo 1 [-e speed 30] [-e hr 1]
```

## 1.2.1
- Telefon ali tablica se določi po najkrajši stranici zaslona (smallestScreenWidthDp ≥ 600 dp ≈ 7"), ne po usmerjenosti ali številu pikslov. Na telefonu (npr. Redmi Note 4, 360 dp) je med treningom en graf: načrt, čez njega zglajena kadenca in utrip. Na tablici sta grafa v dveh vrstah.
- Vsi gumbi nad grafom so enako visoki (44 dp): Pavza, Konec, +1 min in Končaj ogrevanje; graf jih ne prekriva.
- Na začetnem zaslonu je viden samo potek treninga (intenziteta), brez grafa utripa in kadence.

## 1.2.0
- V srčnem načinu ob previsokem utripu najprej predlaga nižjo kadenco (75–85), watte zniža šele po 30 s, če utrip ne pade. Ko je utrip spet v coni, je cilj spet 85–95.
- Regulator cilja sredino cone, v spodnji polovici moč počasi dviguje, spodnja meja je 50 % FTP (ne ostane več na prenizkih wattih).
- Med odseki je 15 s prehod, da moč ne skoči nezvezno.
- Graf v dveh vrstah: zgoraj načrtovana intenziteta (preteklost in prihodnost), spodaj zglajena kadenca (belo, skala levo) in utrip (rdeče, skala desno).

## Srčni senzor in baterija (1.1.1)

- Ena skupna GATT vrsta za oba senzorja: hkrati teče samo ena BLE operacija.
- Če senzor podpira Battery Service (0x180F/0x2A19), aplikacija prikaže stanje baterije (🔋 %) ob utripu, na začetnem zaslonu in med treningom. Če ga ne podpira, ne prikaže ničesar.
- HR watchdog: če 10 s ni podatkov o utripu, aplikacija znova vklopi obvestila. Če jih še vedno ni, se poveže znova; trening teče naprej.
- Diagnostika (adb): `am start -n si.uzorcic.trenazer/.ui.MainActivity -e diag hronly` (samo HR), `-e hrprio 0|1|2` (prioriteta povezave HR), `-e hrauto 1` (autoConnect).

## Licenca
Copyright © 2026 Uroš Zorčič. Koda je objavljena pod licenco **GNU GPL v3.0** (glej [LICENSE](LICENSE)):
uporaba, spreminjanje in deljenje so dovoljeni, predelane različice pa morajo ostati odprte pod GPL-3.0.

## English

Very simple Android app (Slovenian UI, landscape) for indoor training on an **Elite Suito-T** smart trainer over
Bluetooth LE (**FTMS**, ERG mode) with an optional **BLE heart-rate strap** (Heart Rate Service 0x180D, battery 0x180F).
You pick duration and intensity (or an HR zone); the app sets trainer power, prescribes a cadence, shows the cadence
deviation as a −/+ bar and the whole workout as a timeline chart. Adaptive warm-up (+1 min / end warm-up buttons),
HR-zone power controller, auto-reconnect. Android 5.0+, plain Kotlin, no dependencies, ~60 KB APK.

- **Install:** download the APK from [Releases](https://github.com/uzorcic/trenazer/releases) (signed with a debug key)
  and pair sensors inside the app, not in system Bluetooth settings.
- **Build:** JDK 17 + Android SDK 34, then `./gradlew testDebugUnitTest assembleRelease`.
- **License:** GNU General Public License v3.0 (GPL-3.0), see [LICENSE](LICENSE).
