# Flip Charm: Muse na vnějším displeji Galaxy Z Flip5

[English](README.md) · **Česky**


Vnitřní displeje na Flipech často odcházejí. Místo do šuplíku nebo do
elektroodpadu může takový telefon dál sloužit: jeho vnější displej (Flex Window)
se změní na **gadget Muse**, který běží nonstop.

<img src="screenshots/main.png" width="360" alt="Ukázka"> <img src="screenshots/menu.png" width="360" alt="Menu">

## Co umí

- **Animovaný avatar tvého Muse.** Stáhne si jeho obrázek i všech sedm klipů
  (klid, připojování, probuzení, přemýšlení, tvoření, čekání, oslava), pouští ten,
  který se hodí, a bílé pozadí za běhu odstraní. Bez spárování ukazuje
  vestavěný talisman.
- **Vlastní konverzace:** co říkáš Flipu, jde do odděleného chatu Muse, ne do
  hlavního. V ⚙ se dá přepnout nebo začít novou konverzaci.
- **Mluvení:** podržíš avatara, mluvíš, pustíš. Odpověď se ukáže jako text a
  telefon ji přečte (Google TTS, nejlepší offline hlas v jazyce telefonu).
- **Kamera:** dvakrát ťukni a vnější displej je hledáček hlavních kamer.
  Ťuknutí pošle fotku s otázkou „Co je na fotce?“, podržení pošle fotku s tvou
  hlasovou otázkou.
- **Nonstop:** displej nezhasíná (po 10 minutách se ztlumí), po vypnutí
  tlačítkem se avatar za pár sekund vrátí, po restartu se aplikace spustí sama.
- **Jen pro tebe:** když je telefon zamčený, avatar dál svítí, ale mluvení,
  kamera, menu ani text odpovědí nejdou a nic se nečte nahlas. Ťuknutí nabídne
  odemčení PINem nebo otiskem. Protože talisman drží displej zapnutý, zamyká
  telefon sám: po stisku bočního tlačítka a po 3 minutách nečinnosti.
- **Živý, i když se nic neděje:** vestavěný talisman se rozhlíží, mrká,
  poskočí, večer je ospalý a zívá. Z nabíječky má radost, při slabé baterce je
  unavený.
- **V noci potichu:** v tichých hodinách (výchozí 23–7, ⚙) nic nemluví nahlas
  a displej po minutě skoro zčerná. Položený displejem dolů hned zčerná a
  ztichne, zvednutí ztlumený displej probudí.
- **Režim launcheru:** když talismana z vnějšího displeje cokoli odsune
  (tlačítko Domů, domovská obrazovka Samsungu, přejetí), zhruba do vteřiny se
  vrátí. Vypneš ho v ⚙. Samsung si domovskou obrazovku vnějšího displeje drží
  pro sebe a otevřít tam aplikaci dovolí jen uživateli shell. `install.sh` proto
  zapne malou službu přístupnosti (nečte obsah obrazovky, vidí jen, která
  aplikace je navrchu) a spustí drobný pomocný skript, který běží jako shell.
  Pomocník skončí při restartu telefonu, potom znovu spusť `./install.sh`.
- **Tlačítko pro snížení hlasitosti:** podržením mluvíš, krátký stisk zastaví
  odpověď.
- **Časovače:** spustí ho Muse (`charm.timer`), nebo v ⚙ 25minutový časovač
  soustředění s pauzou. Podržením číslic ho zrušíš.
- **Ranní přehled** v čase, který zvolíš v ⚙: Muse popřeje dobré ráno a řekne
  počasí a co tě dnes čeká.
- **Poslední zprávy:** potáhni po avatarovi nahoru a přečteš si posledních pět.
- **Diagnostika** v ⚙: verze, připojení, baterie a její teplota, síť,
  testovací zpráva. Talisman taky upozorní, když se na nabíječce přehřívá
  nebo když se nenabíjí.
- **Widget pro vnější displej** jako záloha, když obrazovku převezme Samsung.
- **Příkazy pro Muse:** Muse vidí zařízení „Flip Charm“ a může sám:

| Příkaz | Co udělá |
|---|---|
| `charm.show` | ukáže na displeji krátkou zprávu (a emoji) |
| `charm.say` | řekne větu nahlas a ukáže ji |
| `charm.battery` | zjistí stav baterie a nabíjení |
| `charm.mood` | na pár sekund ukáže výraz (radost, oslava, láska, údiv, smutek, ospalost) |
| `charm.timer` | spustí na displeji odpočet, který na konci zazvoní |
| `charm.brightness` | nastaví jas displeje |
| `charm.dnd` | na pár minut ztiší telefon |

Muse **nedostane** přístup k shellu ani k souborům telefonu.

## Co budeš potřebovat

1. **Token SDK** z <https://gadgets.muse.ai/settings/sdk-tokens> (`mgst_…`).
2. **Druhý telefon nebo tablet** s aplikací Muse a tvým účtem. Flip se
   nedokáže spárovat sám se sebou. Párování proběhne jen jednou.
3. **Ladění přes USB** zapnuté na Flipu a počítač s `adb`.

### Ladění přes USB bez vnitřního displeje

Pokud `adb devices` telefon ukáže, tuhle část přeskoč. Jinak:

- **Nastavení jde otevřít na vnějším displeji** přes Good Lock → MultiStar →
  *I ♡ Galaxy Foldable* → *Launcher Widget*, případně Nastavení → Pokročilé
  funkce → Labs. Pak O telefonu → Informace o softwaru → 7× ťukni na *Číslo
  sestavení* → Možnosti pro vývojáře → *Ladění USB*.
- **Vnitřní displej nic neukazuje, ale dotyk funguje:** jde to naslepo.
- Až `adb` funguje, `scrcpy` ti ukáže a nechá ovládat celý telefon z počítače.

## Instalace

Sestav aplikaci (níže) a spusť:

```bash
./install.sh
```

Skript nainstaluje aplikaci, udělí oprávnění (mikrofon, kamera, Bluetooth,
spouštění na pozadí), vypne pro ni úsporu baterie a spustí ji na vnějším
displeji. Token vložíš v aplikaci přes **⚙ → Uložit token** (např. ze schránky),
nebo ho předáš skriptu: `./install.sh mgst_…`.

## Párování

Na **druhém** telefonu v aplikaci Muse:

1. Nastavení → Zařízení → Režim pro vývojáře → **Povolit komunitní zařízení**.
2. Nastavení → Zařízení → **+** → vyber `MuseGadget…`, které Flip ukazuje.
3. Potvrď varování. U Wi-Fi vyber nabídnutou síť (Flip už online je).

Párování se dá znovu otevřít přes **⚙ → Spárovat s Muse**.

## Ovládání

| Gesto | Co udělá |
|---|---|
| podržet | nahrát otázku, puštěním odeslat |
| ťuknout | zopakovat nebo zastavit odpověď |
| 2× ťuknout | kamera (v ní: ťuknutí = „Co to je?“, podržení = vlastní otázka, 2× = zpět) |
| potáhnout nahoru | poslední zprávy |
| snížit hlasitost | podržet = mluvit, stisk = zastavit odpověď |
| ⚙ | párování, token, hlas, avatar, stále zapnutý displej, tiché hodiny, ranní přehled, časovač soustředění, otázka k fotce, diagnostika |

Widget přidáš v Nastavení → Displej krytu → Widgety → Muse Charm.

## Jak to funguje

- Protokol (párování přes BLE, šifrované spojení Noise, hlasové zprávy,
  fotky, identita avatara) obstarává **oficiální Python jádro**
  z muse-gadget-sdk (`linux/src/musegadget`, commit `093f530`, Apache-2.0),
  které běží přímo v aplikaci přes [Chaquopy](https://chaquo.com/chaquopy/).
- `charm_bridge.py` ho přizpůsobuje telefonu: úložiště, certifikáty, BLE přes
  Kotlin, bezpečné příkazy, stahování avatara a klipů.
- Kotlin: `CoverActivity` (UI), `CharmView` (talisman a obrázek avatara),
  `ClipPlayer` (animace přes OpenGL s odstraněním bílého pozadí),
  `CameraMode` (CameraX), `GadgetService` (služba nonstop, TTS, hlídání
  displeje), `BleSetupServer` (GATT server pro párování), `CharmWidget`.

- `CoverGuard` (služba přístupnosti) a `charm-helper.sh` (běží jako uživatel
  shell a na požádání aplikace otevře talismana na vnějším displeji): režim
  launcheru. Nápad dělat jako shell to, co Samsung aplikacím zakazuje, je z
  [flip-ctl](https://github.com/RakinRkz/flip-ctl).

## Sestavení

JDK 17, Android SDK (`local.properties` → `sdk.dir`) a Python 3.13 pro
Chaquopy (cesta v `app/build.gradle.kts` → `buildPython`). Pak:

```bash
./gradlew assembleDebug
```

## Tipy pro provoz nonstop

- Nech Flip na nabíječce a zapni **Ochranu baterie** (nabíjení do 80–85 %).
- Displej se po 10 minutách nečinnosti ztlumí a avatar se pomalu posouvá,
  aby se OLED nevypálil.

## Omezení

- Ověřeno na Galaxy Z Flip5 (SM-F731B), One UI 7 / Android 15. Jiné Flipy by
  měly fungovat, číslo vnějšího displeje se ale může lišit
  (`COVER_DISPLAY=… ./install.sh`).
- Vlastní hlas Muse (`stream_tts`) komunitním zařízením zatím vrací chybu, proto
  čte Google TTS. V ⚙ jde zkusit „Hlas: Muse (pokus)“.
- Klipy avatara Muse posílá jen na bílém pozadí. Odstranění bílé je
  odhad podle jasu a sytosti barev.

## Licence

Apache-2.0 (viz `LICENSE`). Přibalené jádro muse-gadget-sdk má vlastní licenci
v `LICENSE-muse-gadget-sdk`.
