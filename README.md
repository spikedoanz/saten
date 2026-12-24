<div align="center">

<img src="docs/readme/banner.png" alt="Gaten — Look up. Save. Study." width="100%">

**Read Japanese anywhere on your Android phone.**<br>
Tap or circle text on any screen to see readings and meanings, turn on live captions for any video,
and save words to Anki in one tap.

<a href="https://play.google.com/store/apps/details?id=com.gaten"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" alt="Get it on Google Play" height="80"></a>
<a href="https://buymeacoffee.com/anuragraut"><img src="https://img.buymeacoffee.com/button-api/?text=Buy%20me%20a%20coffee&emoji=%E2%98%95&slug=anuragraut&button_colour=FFDD00&font_colour=000000&font_family=Lato&outline_colour=000000&coffee_colour=ffffff" alt="Buy me a coffee" height="60"></a>

[![License: GPL v3+](https://img.shields.io/badge/license-GPL--3.0--or--later-4338ca?style=flat-square)](LICENSE)
[![Android 10+](https://img.shields.io/badge/Android-10%2B-3ddc84?style=flat-square&logo=android&logoColor=white)](#install)
[![Works offline](https://img.shields.io/badge/dictionary-works%20offline-111827?style=flat-square)](#privacy)

</div>

## See it in action

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.gaten"><img src="docs/readme/demo.webp" alt="Gaten demo: circle a word in a manga and in a video to look it up and save it to Anki, Gemini live captions with tap-to-look-up, and Anki and WaniKani reviews on Home" width="720"></a>
</p>

<p align="center"><sub>Lookup on a manga page and on a video · Live captions · Anki review and WaniKani on Home</sub></p>

## What it does

When you hit an unfamiliar Japanese word in a game, manga, website, or video:

1. **Start a lookup** from the floating button, the Quick Settings tile, or a hardware key.
2. **Tap a line or circle the text** you want to read.
3. **See each word** with its kana reading and English meaning.
4. **Save it to Anki** in one tap, or tap a kanji for its study page.

No subtitles? Turn on **Live captions** and Gaten writes what's being said in any app as Japanese
text you can tap to look up.

You can also search the offline dictionary directly by kanji, kana, or romaji (`猫`, `ねこ`, `neko`).

## Screenshots

<table>
  <tr>
    <td align="center"><img src="docs/readme/shot-home.png" alt="Home screen" width="200"><br><sub><b>Home</b></sub></td>
    <td align="center"><img src="docs/readme/shot-search.png" alt="Dictionary search" width="200"><br><sub><b>Search</b></sub></td>
    <td align="center"><img src="docs/readme/shot-word-details.png" alt="Word details" width="200"><br><sub><b>Word details</b></sub></td>
    <td align="center"><img src="docs/readme/shot-analytics.png" alt="Analytics" width="200"><br><sub><b>Analytics</b></sub></td>
  </tr>
</table>

## Features

- **On-screen lookup.** Read Japanese in games, videos, manga, browsers, and chats. Videos pause
  while you look a word up.
- **Live captions.** Japanese captions for audio playing in any app. Pick Android's own speech
  recognizer or Gemini with your own API key, then tap any word in a caption to look it up.
- **Offline dictionary.** Built-in Japanese-English dictionary (JMdict) that handles conjugated words.
- **Anki flashcards.** Save words to AnkiDroid with your own deck and card layout, and review decks inside Gaten.
- **Unofficial WaniKani integration (optional).** Connect your account to view kanji pages and do
  lessons and reviews inside Gaten.
- **Progress.** Daily streak plus Anki and WaniKani stats on one page.
- **Light and dark themes.** Pick your own accent color.

## Install

Requires **Android 10 or newer**. [AnkiDroid](https://github.com/ankidroid/Anki-Android) is
optional and only needed for flashcards.

Get Gaten on [Google Play](https://play.google.com/store/apps/details?id=com.gaten), or
[build it from source](#build-from-source). After installing, turn on **Settings → Lookup mode**
so Gaten can read your screen (dictionary search works without it). See the
[setup guide](docs/GUIDE.md#setup-on-a-phone) for full steps.

## Privacy

Dictionary lookup, text recognition, and Anki saving run on your phone and work offline.
Screenshots stay in memory and never leave your device. There is no account and no server. Gaten
only goes online when you connect WaniKani, when you use Gemini live captions (the captured audio
goes to Google with your own API key), or when Google Play downloads the optional text recognition
model. Standard live captions use Android's speech recognizer: on-device when the Japanese
language pack is installed, otherwise the phone's default recognizer, which may use its provider's
servers. See the [privacy guide](docs/GUIDE.md#privacy) for every network request.

## Build from source

Requires JDK 17+, Android SDK (`compileSdk 36`), Python 3, and Node.js 22+. Generate the bundled
databases, install dependencies, and build the debug APK:

```sh
python3 tools/build_jmdict_db.py
python3 tools/build_examples_db.py
python3 tools/build_rtk_db.py
npm install
./gradlew :app:assembleDebug
```

See [Building from source](docs/GUIDE.md#building-from-source) for details.

## Learn more

- [Guide](docs/GUIDE.md) — setup, how lookups work, text recognition, Anki, WaniKani, and privacy
- [Design docs](docs/README.md) — design language and architecture notes

## Support Gaten

Gaten is free and has no ads. If Gaten helps you, you can support its development:

- [Buy Me a Coffee](https://buymeacoffee.com/anuragraut)
- [Leave a review on Google Play](https://play.google.com/store/apps/details?id=com.gaten)

## Disclaimer

Gaten is an independent, unofficial app. It is not affiliated with or endorsed by WaniKani or
Tofugu, Anki, or AnkiDroid. Their names are used only to describe compatibility.

## License

Licensed under [GPL-3.0-or-later](LICENSE). Started as a fork of
[CircleToSearch](https://github.com/AKS-Labs/CircleToSearch) by AKS-Labs. Dictionary data is from
[JMdict](https://www.edrdg.org/) (CC BY-SA 4.0). See
[credits](docs/GUIDE.md#credits-and-licences) and [NOTICE](NOTICE) for full attributions.
