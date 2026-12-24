# Gaten guide

The full reference for how Gaten works: the lookup pipeline, setup, recognition engines, the
WaniKani and Anki integrations, the project layout, privacy, and credits. For a short overview,
see the [README](../README.md).

## How it works

1. **Trigger** — the floating bubble on screen, the Quick Settings tile, or the OnePlus Plus Key
   (remapped with Key Mapper). Either way a lookup is requested from outside the app.
2. **Capture** — the accessibility service calls `takeScreenshot()` and freezes the current screen.
   Surfaces marked `FLAG_SECURE` (DRM video) come back blank; Gaten never tries to bypass them.
3. **Detect** — as soon as the overlay opens, ML Kit finds the lines on the whole screen and indexes
   each one with a box per character for hit testing. Those boxes are not drawn: only your own
   selection is highlighted, so the frozen screen stays uncluttered.
4. **Read** — the selected recognition engine reads those lines in the background and replaces each
   one's text as it lands, biggest boxes first. Google ML Kit's Japanese recognizer is bundled, so it
   is the default and reads out of the box with nothing downloaded; PP-OCRv6 Medium can be chosen
   instead, delivered in the background by Google Play's asset pack on a Play install. A line the
   selected engine cannot read — a failure, a model that is not installed, or an answer slower than
   2.5 s — keeps ML Kit's own reading.
5. **Tap or circle** — tap text to select its entire indexed line and all its words, or circle some text.
   A tap highlights the whole box immediately and answers from the index, reading only that line.
   While drawing, the loop is cut clear of the dim and filled with a soft wash of your accent; on
   finger lift the loop and the dim disappear and only the characters it enclosed stay marked, one
   rounded accent-tinted block per line, while the lookup runs and the result is shown.
   A circle always crops the exact rectangle that was drawn and reads it with the selected engine —
   index or no index, Japanese in the index or not — and the index lines the loop actually covered
   then add the words they hold behind that reading, deduplicated. The rest of the screen keeps being
   read behind the result.
6. **Repair** — common OCR confusions are fixed against the dictionary before lookup (ー/一,
   カ/力, ロ/口, 猫/描 and similar), only where that makes the dictionary match more of the line.
7. **Dictionary** — the text is scanned for words (with deinflection) against a bundled SQLite
   database built from JMdict and JMnedict, and the overlay lists the matching entries.
8. **WaniKani** (optional) — with a token connected, the kanji of the looked-up word appear as tiles
   under its entry. Tapping one shows WaniKani's page for that kanji inside the sheet — meanings,
   on'yomi and kun'yomi, the radicals it is made of, and WaniKani's mnemonics — and tapping one of
   those radicals opens that radical's own page. Each page is cached, so it stays readable offline,
   and a button opens the real page on wanikani.com (see *Optional WaniKani reference pages*).
9. **Add to Anki** — when AnkiDroid is installed, a button on the result adds the word to your
   configured deck and note type through AnkiDroid's instant-add API. Open **Settings → Anki cards**
   to choose the deck, tags, field mapping and card layout. Export stays on-device. Once the word
   is in Anki the button becomes **Remove from Anki**, which asks before deleting its note, cards
   and review history.

Steps 2–7 are fully offline. Gaten makes no network request of any kind until — and unless — the
reader connects WaniKani (which checks the token) and then opens a kanji, looks at the Analytics tab,
or reviews what is due.

**Settings → Appearance** lets you choose the light/dark theme and accent
independently. The home-screen icon follows the light/dark mode: the app ships a light and a dark
tile and switches its launcher entry between them. *System* uses an Android night-qualified icon
that follows the device's own mode even while Gaten is closed. Switching between light and dark
crossfades the current screen over 260 ms, respecting Android's reduced motion setting.
Two things stay with the launcher — when it redraws its copy of the icon, and, if it draws themed
(monochrome) icons, the colours it draws the glyph in. Gaten ships a single neutral ladder, so the
accent picker changes the one colour in the app while the paper and text stay as designed.

## Inside the app

The bottom navigation separates four tasks:

- **Home** — a dictionary-search entry point, the configured Anki deck's review counts when access
  is already granted, and screen-lookup status and controls. Opening Home never requests Anki access
  just to populate counts.
- **Search** — type a Japanese word, kana reading, or romaji. Exact matches and dictionary forms of inflected
  words come before related prefix matches. Open an entry to read its definitions, inspect its kanji,
  or add that specific entry to Anki using your saved deck and card settings. Search works without
  screen-access permission or either optional integration.
- **Review** — the landing page offers the two places you can study: AnkiDroid's decks, and WaniKani
  when a token is connected. Choosing a deck starts its session immediately; WaniKani connects first
  if it has to, then opens a page showing what is due for review and which lessons are waiting to be
  learned. An active session keeps the reveal, the rating controls or the answer field in focus, with
  bottom navigation hidden until you leave it (see *Reviewing in Gaten*).
- **Settings** — focused pages for Screen lookup, Text recognition, Anki cards, WaniKani, Appearance,
  and About. Hardware-key setup and model management live here rather than on Home.

Search is Japanese-to-English dictionary lookup: enter kanji, hiragana, katakana, or romaji,
including inflected Japanese forms. Common shortened spellings such as `tokyo` and `ramen`
use a loose reading index after exact matches. English definition search is not supported.
No search query is sent to a server. Kanji reference pages still require the optional WaniKani
connection described below.

In-app navigation uses AndroidX Navigation 3, with a saved back stack for each tab. Word details,
kanji and radical reference pages, and settings use the same destination transitions and Back
behavior. Settings opened from a word return to that word. Review reveals and ratings stay inside
the current session, and leaving an edited Anki configuration still asks before discarding it.

### Closing the lookup

A lookup is only useful on the screen the reader is looking at, so the overlay closes itself when
that stops being true, and a trigger that cannot start one is refused:

- **The screen goes off, the phone locks, or an always-on display comes up.** A pending capture is
  dropped and a trigger while locked is ignored. Unlocking (or the screen coming back on) restores
  the floating button, never the old lookup.
- **An incoming call or a firing alarm.** These arrive two ways: as a posted notification
  (`TYPE_NOTIFICATION_STATE_CHANGED`, no extra permission needed) and as the dialer's or clock's own
  window. A *missed* call and an *upcoming* alarm reminder do not close a lookup: the notification
  has to be an incoming call (`CallStyle` metadata, incoming call type), a legacy full-screen CALL,
  or an ALARM-category notification
  with a full-screen intent, which is how the ring and the alert are shown.
- **The power menu or another SystemUI dialog.** These are recognised from the window event,
  including framework dialogs whose class does not identify the power menu specifically.
- **The display rotates (including a half-turn), unfolds or is otherwise reshaped** — while a capture is still pending or
  while the frame is on screen. The frozen frame is in the pixels of the screen it was taken from,
  so it is closed rather than rescaled; ordinary layout changes — the keyboard, a split-screen
  divider, a font change — are ignored.
- **The accessibility service is unbound or destroyed, or the app's task is finished** (including
  being taken off recents, where the platform chooses whether to deliver the callback).

The media the lookup paused is left **paused** for all of these — and so is a pause that was still
landing when the lookup ended, because the frozen frame had already asked for it. The reader should
not hear a video play on under a call, and a player that has already raised its controls must not be
started again behind them. The reader's own dismissals — back, the scrim, the trigger toggle — play
it back as before, and a close that beats the pause cancels it.

Foreground app changes cancel a capture that is still on its way to the screen. Once the frozen frame
is up, the app beneath it is behind an opaque window, so a window event from it no longer ends the
lookup. Each callback is tied to its capture, so a late success or failure cannot reopen a closed
lookup or alter a newer request.

What this does **not** promise: the power menu, an OEM dialer's in-call screen, or a clock's alarm
screen each have their own window class names, and only the ones listed above are recognised; an
OEM that names them differently may only be covered by the window focus the overlay loses anyway.
The same is true of whether OxygenOS delivers any given accessibility event — that is the part most
likely to need a real device to confirm.

## Setup on a phone

1. **Install the APK** for your ABI (`arm64-v8a` on modern phones).
2. **Turn lookup mode on** — *lookup mode* is the app's name for Gaten's accessibility service
   being enabled: open **Settings → Lookup mode** and tap **Turn on** (the same button sits on
   **Settings → Screen lookup**), read the disclosure and accept. Android's Accessibility screen
   opens; enable **Gaten** there. Manual dictionary search does not need this permission.
3. **Add the Quick Settings tile**: on Android 13+, tap **Add tile** under **Settings → Screen lookup** and confirm
   Android's dialog. On older versions, add Gaten through the Quick Settings editor. The home row
   reflects **Added** and returns to **Add tile** when Android reports removal. Removal itself
   belongs to the Quick Settings editor; Android provides no app-side remove-tile API.
   Tapping the tile starts a lookup; if the accessibility service is not enabled, it opens
   accessibility settings instead.
4. **Optional — bind the Plus Key.** The OnePlus Plus Key is intercepted by OxygenOS before apps
   see it, so it needs Key Mapper running in Expert Mode on Shizuku:
   1. Developer options → **Disable permission monitoring** → ON (Shizuku's documented
      ColorOS/OnePlus fix).
   2. Start Shizuku over adb. It must be started again after every reboot.
   3. Key Mapper → Settings → **Expert Mode**: allow Shizuku all the time, start Expert Mode, and
      turn on auto-start/keep-alive.
   4. Key map: Trigger → **Other** → *Record with Expert Mode* → press the Plus Key (records
      `Scan code 735`, device `gpio-keys`). Actions → **Send intent** → **Broadcast receiver**,
      Action `com.gaten.action.TRIGGER_LOOKUP`, Package `com.gaten`. The earlier action
      `com.gaten.app.action.TRIGGER_LOOKUP` is still accepted. A map made for an older build may
      still target the package `com.gaten.app`; change it to `com.gaten`, because a broadcast
      scoped to a package that is not installed is dropped whatever its action.
   5. Set the OxygenOS Plus Key function to **`nothing`** so no stock action fires as well.

   The trigger is a toggle: firing it while the panel is open closes the panel instead of starting
   another lookup.

5. **Optional — customize Anki cards.** Open **Settings → Anki cards**. The default is the
   existing Gaten deck and three-field note type. Enter a deck name (including nested names such
   as `Japanese::Reading`) or allow AnkiDroid access to choose an existing deck. Add space-separated
   tags if wanted. New decks and Gaten note types are created only when you export a word.
   - Choose **Gaten cards (customizable)** to edit the front/back HTML and CSS. Available fields
     are `{{Expression}}`, `{{Reading}}`, and `{{Meaning}}`; the back can use `{{FrontSide}}`.
     Conditional sections such as `{{#Reading}}…{{/Reading}}` are supported. Changed layouts use a
     separate note type for future exports, leaving existing cards and AnkiDroid template edits
     intact. Restoring defaults uses the original Gaten note type.
   - The card is the word, its reading and its meaning — the glosses over their parts of speech. No
     sentence is exported: neither a dictionary example nor the line the word was read from.
   - Or choose an existing standard note type and map each of its fields to Expression, Reading,
     Meaning, or Leave empty. Its templates and styling remain managed in AnkiDroid.
     Expression must appear somewhere, and the first field must have a value for each exported
     word. Cloze note types are not supported. If fields change in AnkiDroid, select the note type
     again and save the updated mapping.
   - Duplicates are checked against the mapped first field within the selected note type across
     all decks. A new layout creates a different note type, so its duplicate history is separate.
     Removal deletes only the matches whose expression and reading fields also agree with the word
     — in any deck, including notes you wrote yourself — after a short confirmation that names
     the deck.
   - Tap **Save** to apply your settings. Without database access, the lookup uses AnkiDroid's
     share screen; choose the deck and note type there. Gaten settings apply to direct export.
   - **Review** in the bottom navigation or **Review cards** on Home reviews these decks inside Gaten, with
     AnkiDroid doing the scheduling (see *Reviewing Anki cards in Gaten*).

   The deck/note-type/field-mapping workflow follows established patterns in
   [Yomitan](https://yomitan.wiki/anki/) and
   [asbplayer](https://docs.asbplayer.dev/docs/reference/settings/). Gaten uses AnkiDroid's local
   provider instead of their AnkiConnect transport; no code was copied from these projects.

6. **Optional — connect WaniKani.** Open **Settings → WaniKani**, create
   a personal access token on WaniKani (read access alone is enough for the reference pages; reviewing
   what is due also needs the permission WaniKani lists for creating reviews), and paste it in. Gaten
   checks the token against WaniKani before storing it, and keeps it outside the backup set.
   **Disconnect** removes the token and every cached page. See *Optional WaniKani reference pages*.

## UI stack

The in-app UI is React Native (0.86.3, Fabric / new architecture, Hermes). `MainActivity` is a
`ReactActivity` and renders the JS app from `index.js` → `App.js` → `src/rn/ui/`: three tabs
(Home / Analytics / Settings) with per-tab stacks via React Navigation, a custom bottom bar
(hidden under pushed pages, which is what the review flow is), and a theme resolved on the Kotlin
side.
JS talks to the Kotlin logic through bridge modules in `app/src/main/java/com/gaten/app/rn/`
(dictionary search, Anki review/export, WaniKani, theme, haptics, recognition choice, platform
utilities) — no business logic is duplicated in JavaScript.

The accessibility lookup overlay retains its independent service window and navigation, still
drawn in Compose inside `OverlayWindowController` — it never touches the activity UI.

Dependencies: Kotlin `2.2.21`, AGP `8.11.0`, RN `0.86.3` (New Architecture) with
`react-native-reanimated` `4.7` + `react-native-worklets` `0.13`, React Navigation `7`.
Motion: a 380 ms emphasized horizontal page slide for tabs (bottom-tabs `transitionSpec` + a
custom scene interpolator) and for pushed pages (native-stack, platform animator), the review's
step swaps on a Reanimated shared value with parallax, staggered list entrances and a Material
tab indicator in the bottom bar — see `docs/rn-migration/PLAN.md` § Motion. The overlay keeps its
own sheet slide. Appearance settings include optional feedback sounds for answers, ratings and
matches, off by default; haptics respect the phone's settings.

## Building from source

Requirements: JDK 17 or newer and an Android SDK with `compileSdk 36` (set `ANDROID_HOME` or
`local.properties`), plus Python 3 for the dictionary builder and Node.js 22+ for the React
Native toolchain.

```sh
# 1. Generate the dictionary asset (stdlib only; downloads JMdict/JMnedict and verifies SHA-256).
python3 tools/build_jmdict_db.py

# 2. Generate the example-sentence asset (stdlib only; downloads the Tanaka Corpus, SHA-256 pinned).
python3 tools/build_examples_db.py

# 3. Generate the Remembering the Kanji asset (stdlib only; downloads one pinned final.csv, SHA-256
#    pinned). See the redistribution checkpoint in docs/jp-prototype/rtk/DATA.md.
python3 tools/build_rtk_db.py

# 4. Install the JavaScript dependencies.
npm install

# 5. Build the debug APK (debug builds load JS from Metro: run `npm start` before launching).
./gradlew :app:assembleDebug
```

All three database assets (`app/src/main/assets/db/jmdict.sqlite`,
`app/src/main/assets/db/examples.sqlite` and `app/src/main/assets/db/rtk.sqlite`) are generated and
gitignored, so the build fails early with a clear message if any builder was skipped.

For publishing a build from `dev` to Google Play internal testers, follow the
[internal testing release instructions](../.github/DEPLOYMENT.md).

## Text recognition engines

ML Kit locates the text: it finds the lines for selection and indexes each one with a box per
character for hit-testing. ML Kit's Japanese recognizer is also bundled and is the default, so a
fresh install reads text out of the box with nothing to download. A downloadable engine turns each
line box's crop into text and can be chosen in **Settings → Text recognition**:

- **ML Kit** — bundled, always installed, and the default. Google's on-device Japanese text
  recognition reads the lines it detects, so lookups work on a fresh install and it is what the
  optional engine falls back to.
- **PP-OCRv6 Medium** — *recommended*. PaddlePaddle's
  [PP-OCRv6_medium_rec](https://huggingface.co/PaddlePaddle/PP-OCRv6_medium_rec_onnx) ONNX (76.6 MB),
  for ordinary screen and novel text. On a Google Play install it arrives in the background through a
  fast-follow asset pack, with no settings trip and nothing to press; an install Google Play did not
  make cannot get it.

There is no automatic image classifier: the engine is the reader's manual choice. Only ML Kit ships
inside the app; PP-OCRv6 Medium ships in neither the APK nor the base module, and Google Play's
fast-follow asset pack is the only way to get it — Play delivers the files and verifies the transfer,
while Gaten never downloads the model itself, so a build Play did not install has no copy to read and
keeps reading with ML Kit. Pressing **Download** on a Play install only asks Play for the pack (Play
shows its own confirmation if the download needs the reader's agreement), and recognition works
offline once the files land. An engine that is not installed, fails, or returns nothing usable leaves
ML Kit's reading in place — or, for a circle or a tap, has ML Kit read that crop — and a confident
misread is not detected. Recognition is recognition only — the line boxes always come from ML Kit —
and it reads one line at a time, so a selection spanning several lines, or vertical text, may read
badly. The exact sources, hashes, input shapes, delivery detail and limits are in
[docs/ocr-engines.md](ocr-engines.md).

Whichever engine reads a line, the line's final text decides whether it stays: a line with no
Japanese in it is dropped, so Latin and digit lines do not stay on screen as text. A circle does not
depend on the index: Gaten crops the exact rectangle that was drawn and reads it with the selected
engine, whatever the index found elsewhere on the screen, and the index lines the loop actually
covered then add the words they hold behind that reading, deduplicated.

Nothing waits for it. The overlay is usable as soon as ML Kit's index exists; the lines are then read
in the background, biggest boxes first, and a tap waits only for the line it touched — one, usually,
at 2.5 s at the very worst. A circle's crop is read before the lines it covered are, so the answer
never queues behind them. Any line it cannot read (a failure, a timeout, or a runaway answer) keeps
ML Kit's text for that line, and the rest of the screen keeps being read behind the result sheet, so
the next gesture usually needs no wait at all.

The engines are not kept for the life of the process. Once no lookup has used them for 90 seconds —
or when the system asks for memory, or when the accessibility service is torn down — Gaten releases
them (the selected recognizer's ONNX session and ML Kit's Japanese recognizer). The next lookup
builds them again from the installed local files.
Cleanup waits for active recognition, including ML Kit tasks whose awaiting lookup was cancelled.
The memory reduction has not been measured on the current version.

No optional recognition weights are bundled: the APK and the base module carry none of them, and the
model arrives only through Play's fast-follow asset pack, pinned to one upstream revision and verified
when the pack is staged, and then runs offline. ML Kit's text-detection *and* recognition models are
included and are the default, so a fresh install reads without a download. The model lives in Play's
own storage, so there is nothing app-owned to keep out of backup or device transfer.

## Optional WaniKani reference pages

Gaten is an offline reader, so none of this is on by default. Connect a WaniKani personal access
token and the kanji of a looked-up word get a second layer: WaniKani's own reference content, fetched
for the one character that was tapped and kept on the device.

**What it shows.** Under the entry for a looked-up word, each distinct kanji of its headword is a
tile. Tapping one opens WaniKani's page for that kanji inside the sheet — its meanings, its on'yomi
and kun'yomi, the radicals it is made of, and WaniKani's meaning and reading mnemonics — with the
dictionary entry one Back away. Tapping a radical in that composition opens the radical's own page,
drawing included: the radicals no font has are rendered from the SVG WaniKani serves for them. A
button on either page opens the real page on `wanikani.com` in the browser.

**Where a kanji or word stands, in lookups.** With a token connected, the lookup sheet and the word
page mark the headword and each kanji tile with where it stands on the account: five pips, one more
filled for each group from Apprentice to Burned (a lesson that is waiting is five outlines; a locked
subject, or one the account has nothing for, gets no mark), always with the group's name beside it or
in the control's accessibility label. The marks are read from the on-device assignment copy plus a small
index of the characters of the subjects those assignments point at (`GET /subjects?ids=`, at most 100
ids a request, filled a few requests at a time when the app comes to the foreground and kept per
account). A lookup itself never makes a request and never waits on one: with no copy yet, or while
offline, it shows what the copy says or nothing. The kanji page adds "as of <time>" when the copy is
more than a day old. **Settings → WaniKani → Show WaniKani progress in lookups** turns it off;
**Disconnect** deletes the index with the rest of the account's copy.

**What it reads, and what it writes.** Three things here are the account's own. `GET /user` is read
for the subscription's entitlement, so content above the account's levels is marked as such rather
than shown (a free account covers levels 1–3). And with a token connected, the **Analytics** tab reads
the account's study progress: the level, the reviews available now and over the next 24 hours
(`GET /summary`), how many items sit in each of WaniKani's review stages — six count-only
`GET /assignments` requests that ask for the count of a filtered scope and throw the page away — the
account's cumulative reading and meaning accuracy and the subjects it gets wrong most often
(`GET /review_statistics`), and the level history its levels were passed through
(`GET /level_progressions`). That one snapshot is also what Home's due figure and the review page's
next-hour count are drawn from. The **Review** page reads the review queue itself — `GET /assignments?immediately_available_for_review=true`
and the `GET /subjects` behind its ids — and sends each finished subject back with one `POST /reviews`.
It also reads the lesson queue (`GET /assignments?immediately_available_for_lessons=true`) and starts
a finished lesson with `PUT /assignments/<id>/start` — the only documented way to complete one, since
a lesson quiz is never sent as a review (see *Reviewing WaniKani subjects in Gaten*). No other account
data is read, and the only writes are the review or lesson the reader has just finished. The Anki
export is untouched: nothing from WaniKani goes into a note, and no Anki card gains a WaniKani view.

**Connecting.** Create a token on WaniKani's *Personal access tokens* page — read access alone is
enough for these pages, and reviewing what is due also needs the permission WaniKani lists for
creating reviews — and paste it into **Settings → WaniKani**. Gaten checks it against `/v2/user`
before storing it, so a token on the device is always one WaniKani accepted, and the field is cleared
the moment it is saved: the token is never shown or logged again, and it is sent only to
`api.wanikani.com` — the image requests to `cdn.wanikani.com` carry no token at all. It is stored in
app-private storage outside the backup set, encrypted with an Android Keystore key, so it is in
neither a cloud backup nor a device-to-device transfer. **Disconnect** deletes the token and everything
Gaten keeps for the account: every cached page, the assignment copy, any answers still waiting to be
sent, and the review ledger (see *What stays on the device*).

**Offline and caching.** A page is cached as it is fetched; from then on the saved copy answers
without touching the network at all, and the sheet says so. A miss while offline says exactly that,
and **Retry** asks WaniKani again. Nothing is prefetched: a request is made only when you connect,
recheck, or open a kanji or radical.

**Coverage limits.** WaniKani's content covers its own curriculum — large, but not every kanji. A
kanji outside it has no page, and Gaten says so rather than inventing meanings, readings or
mnemonics; a radical above the account's level says that too. Radical names are WaniKani's own
mnemonics, not linguistic definitions. Every kanji of a word stays tappable either way, and each of
these outcomes is stated in the sheet instead of leaving an empty page.

**The token cannot be typed in the overlay.** The lookup overlay belongs to the accessibility
service and cannot offer a keyboard reliably, so a kanji page with no token connected — or with a
token WaniKani has rejected — explains that and offers **Open Gaten**, which brings this app up over
the overlay.

**Requests.** Connecting and rechecking ask WaniKani for the account (`GET /user`), sending the token
in an `Authorization` header; opening a kanji or one of its radicals sends that character or that
subject id, with a kanji's composition adding its own radicals' ids. All of it goes to
`api.wanikani.com` over HTTPS, plus `cdn.wanikani.com` for the SVG of a radical that has no
character. Redirects are refused outright and the token is never logged. The account's own lesson
batch size is read from the same `GET /user`, and a vocabulary word's recording is fetched, once, from
`files.wanikani.com` (or the older `cdn.wanikani.com`) over HTTPS when you press play or turn autoplay
on: that request carries no token and nothing about you, is held to the same no-redirect rule, and the
file is kept in the app-private cache (at most 50 MB, least recently used first; Disconnect clears it).
Pausing lessons while Apprentice is high, the pronunciation voice and a lesson batch left part-way all
live on the device alone — the Apprentice count comes from the local assignment copy, and the batch is
kept as subject ids and a position, never what you typed. The scanned sentence, the
other words of the lookup and the screenshot are never sent. The account's own study progress — the
level, the review availability, the per-stage counts, the cumulative accuracy and the level history
the Analytics tab shows — is requested only by the screens that show it — the Analytics tab, Home's
WaniKani card and the review page — from `api.wanikani.com` alone, and kept on this device; the queues
the **Review** and lesson pages open are requested only for those pages, and what they read of your
assignments is kept in a small on-device copy (see *What stays on the device*). Nothing else about the
account is read, and
the only writes are the review or lesson the reader has just finished — see *Reviewing WaniKani
subjects in Gaten*.

**What stays on the device.** Besides the cached pages and the entitlement, Gaten keeps three things
per connected account, in the same app-private folder as the token (outside the backup set), in a
subfolder named by a digest of that account's token — never the token, and never shared between two
tokens:

- **An assignment copy**: for each assignment, its id, subject id, SRS stage and the times it was
  unlocked, started, passed, burned and is next due — no subject content. The review and lesson queues
  are built from it after a quick sync that asks WaniKani only for what changed since the last one
  (`updated_after`); the first sync reads everything, page by page. If WaniKani cannot be reached, the
  queue is shown from the copy and says it may be out of date.
- **Pending answers**: a finished review is written to the device *before* it is sent, so it survives
  the app being closed or killed; it carries the assignment and subject ids, the number of wrong
  meaning and reading answers, and the time you finished it — never what you typed. Each is sent as
  `POST /reviews` when the app opens, when the WaniKani page opens and before a new session; the Home
  page of WaniKani says how many are waiting, and a review WaniKani refuses stays listed until you
  dismiss it rather than disappearing.
- **A review ledger**: one short line per review WaniKani accepted (the review's id, the assignment and
  subject, the SRS stage before and after, the wrong-answer counts and the time), capped at the latest
  20,000, kept for statistics on this device.

**Disconnect** deletes all three along with the token and the cached pages.

**Attribution.** WaniKani and its content belong to [Tofugu LLC](https://www.wanikani.com/). Gaten's
WaniKani pages are an unofficial third-party reference: Gaten is not affiliated with or endorsed by
WaniKani, and no WaniKani content is bundled in the APK or exported to Anki — each page is fetched
through the public API when the reader asks, and cached on that device.

## Remembering the Kanji reference (offline)

Kanjis do not have to go through WaniKani. **Settings → Study → Kanji reference** chooses between
**WaniKani** and **Remembering the Kanji**, which answers every kanji page from a dataset bundled
with the app. A device that has never chosen follows the WaniKani connection: **WaniKani** while an
account is connected, and **Remembering the Kanji** — which needs no account, token or network — when
none is. An explicit choice is stored on the device and kept whatever the connection does. Either
way it applies immediately to every surface that opens kanji details — the word page, the
accessibility lookup overlay and the Anki review answer side — and only changes what a reference
page shows. The WaniKani connection has its own settings page; reviews, lessons, analytics and the
stored token are not touched.

Remembering the Kanji needs no account, token, network connection or additional download, and it
works the first time the app is opened. A kanji page shows the RTK keyword, Heisig's story, the
Heisig primitive comment when the dataset carries one, and the first Kanji Koohii community mnemonic
with its author and date; **View other stories** expands the rest in place. Emphasis in the source
prose is preserved, and a kanji the dataset does not carry says **Not available in Remembering the
Kanji** instead of showing an empty page.

The dataset covers 2,991 kanji from the [Remembering the Kanji stories
extract](https://github.com/Arthur944/remembering-the-kanji-stories): 2,182 carry a Heisig story, 132
a primitive comment, and every row at least one community story. `tools/build_rtk_db.py` pins one
`final.csv` revision by commit and SHA-256, builds an indexed SQLite asset, and records the
provenance in `docs/jp-prototype/rtk/DATA.md`. The asset is generated at build time and gitignored,
never committed: it repackages third-party prose whose redistribution rights have **not** been
cleared, which is a stated release checkpoint before a store build may bundle it.

## Reviewing in Gaten

There is no Review tab: the bottom navigation is **Home / Analytics / Settings**, and studying is a
page Home opens. Home's **Anki** and **WaniKani** cards are the two ways in — the Anki card opens the
deck list directly (or the state that stops it: no AnkiDroid, no permission, no collection), and the
WaniKani card opens the connection state, or the WaniKani page once a token works. There is no
landing page and no separate start step: choosing a deck opens its session, and WaniKani opens a page
showing what is due for review and which lessons are waiting; each row opens what it holds. The page
is full-screen, so the floating bottom navigation is away for all
of it and Back is one step out.

### Reviewing Anki cards

AnkiDroid still does everything that decides when a card comes back: Gaten asks it for the next due
card, shows the question, reveals the answer, and sends the rating you pick back to it through the
same content provider AnkiDroid shares with other apps. Nothing is scheduled, counted or remembered
on Gaten's side, and no network is involved — this is on-device provider access, like the export.

- **Decks.** Every deck AnkiDroid reports is listed with its own counts, and tapping one starts it —
  there is no separate start step and no selection to set first. The deck's queue, its limits and its
  scheduler are AnkiDroid's; Gaten never invents a card order.
- **Cards.** The question and answer are rendered by AnkiDroid, styling included, in a WebView that
  runs no JavaScript and has no file, content or network access. Gaten's own chrome is the compact
  header — the deck's name and the reader's place in it, *x* of *y* — the progress line under it, the
  reveal button, the rating buttons (each labelled with the interval AnkiDroid reports for it), and,
  on the answer side, the WaniKani kanji of the note's own fields — the question side never shows
  them, so the answer cannot leak through a kanji page.
- **Ratings.** One tap sends one rating: Again, Hard, Good or Easy, in the order AnkiDroid's intervals
  arrive. The buttons are disabled while a rating is in flight, and a rating whose outcome AnkiDroid
  did not confirm is never sent a second time (the provider applies every update it receives and
  offers no undo), so the screen then only offers the next card.
- **Nothing due** is a finished deck, shown as such, and kept apart from any failure.
- **What Gaten cannot show.** AnkiDroid serves media files to other apps for *insertion* only, so
  images and sounds in a card do not appear here; the screen says how many the card uses and offers
  **Open AnkiDroid** for cards whose media really matters. A card with a typed answer shows the answer
  as AnkiDroid renders it, without the interactive comparison, so the rating stays the reader's own —
  which is how Anki grades anyway. MathJax and any other script-driven rendering do not run either,
  for the same reason: no JavaScript.

### Reviewing WaniKani subjects

With a token connected, Home's WaniKani row opens one page with two rows: what is due for review, and
the lessons that are waiting. Without a token it opens the connection screen first.
Each row is the whole action — the count it holds with its caption on the right, and a green check with
`All caught up` when that queue is verified empty; a locked account says so honestly instead. Both rows
stay visible whatever their state, and the next review time is shown when WaniKani gives one.

- **The queue** is WaniKani's: `GET /assignments?immediately_available_for_review=true&hidden=false`,
  then one `GET /subjects?ids=…` for the subjects behind those assignments, ordered by when each came
  up. It is read fresh every time and kept nowhere — an item answered a minute ago is a stale
  question.
- **The prompts** are the subject's own. A kanji or a vocabulary asks for its meaning and then its
  reading; a radical and a kana vocabulary ask for their meaning alone, because that is all WaniKani
  records for them. A radical WaniKani has no character for is drawn from the same cached image the
  reference pages use — its name is the answer, so its name cannot be the prompt.
- **Answering** compares against the answers WaniKani itself accepts: the meanings it marks
  `accepted_answer` plus its whitelisted auxiliary meanings, and its accepted readings folded to
  hiragana. A reading typed in romaji is converted by the same WaniKana port the dictionary search
  uses, so `yama` and `やま` are the same answer. A wrong answer is counted, shows the right one, and
  has to be typed before the subject moves on — WaniKani's own rule.
- **Submitting.** The review is sent once, when every part of that subject has been answered, with the
  number of wrong meaning and reading answers: `POST /reviews` with the subject id. A submission that
  fails keeps the finished answer and offers **Send again**; a token WaniKani refuses asks for a
  reconnect instead, because retrying a refused token would only fail again. Nothing is ever sent
  because an animation finished, and a review whose answer is still in the field is not sent at all.
- **Lessons.** The page's second row reads the lesson queue
  (`GET /assignments?immediately_available_for_lessons=true&hidden=false`) and teaches a batch of five
  one card at a time — the character or its image, the meanings and readings with their mnemonics, and
  example sentences for vocabulary — then quizzes each one exactly like a review. A subject is finished
  with `PUT /assignments/<id>/start`, which moves it into the review queue; WaniKani's own reference is
  explicit that a lesson quiz is not submitted as a review. Each subject is started the moment its quiz
  is passed, so leaving mid-batch keeps what was finished, and a failed start keeps the answer and
  offers **Send again** — starting an assignment twice is the same as starting it once.

## Project layout

- `.` (root package) — app entry points: main screen, lookup overlay, trigger receiver, Quick
  Settings tile, accessibility service.
- `ocr/` — on-device OCR. ML Kit Japanese finds the lines, is the bundled default recognizer, and is
  the fallback reading; the full-screen text index (`ScreenText*`, `ScreenHits`) and `OcrRepair` live
  here. Recognition is ML Kit plus one optional engine, PP-OCRv6 Medium: `PpOcrModel` owns the
  catalogue (the file names and the exact sizes a complete pack must hold), `PpOcrPack` the Google
  Play fast-follow asset pack that delivers those files, and `PpOcrEngine` (with `PpOcrGeometry`,
  `PpOcrPreprocess`, `PpOcrCtc` and `PpOcrVocabulary`) runs the ONNX session. `RecognitionPreference`
  stores the selected `RecognitionMode`; `ScreenLineReader` is the per-session cache that replaces
  each line's text as the engine reads it and drops the lines whose final text has no Japanese;
  `OcrModels` releases the engines when idle; `OcrLinePolicy` decides when an answer is kept; and
  `LineCrop` is the shared line-box geometry. The pack is the one part of `ocr/` that involves the
  network, and only through Play's own API — the app never opens a model download. See
  [docs/ocr-engines.md](ocr-engines.md). The app's other network code is the optional WaniKani
  client in `wanikani/`.
- `anki/` — AnkiDroid export plus deck, tags, field-mapping and card-template preferences, and the
  provider reader behind the in-app review screen (queue, rendered card HTML, rating).
- `wanikani/` — the optional WaniKani client: the token (Keystore-encrypted, stored off the backup
  set), the API calls to `api.wanikani.com` under the account's level entitlement, and the on-device
  cache of subjects and radical images.
- `rtk/` — the offline Remembering the Kanji reference: indexed lookup by character
  (`RtkRepository`), the mnemonic column's decode, and the stored choice of which reference a kanji
  page shows (`KanjiReferenceSource` / `KanjiReferencePreference`).
- `dict/` — offline dictionary: SQLite access (`JmdictRepository`), typed-word search
  (`DictionarySearch`), OCR word scanning (`WordScanner`) and deinflection (`Deinflector`).
- `data/` — `BitmapRepository`, the in-memory hand-off of the captured screenshot.
- `rn/` — the React Native bridge: native modules exposing the dictionary, Anki, WaniKani, theme,
  feedback, recognition choice and platform utilities to JS, plus the `GatenCardWebView`
  view manager used by the review card and the radical image.
- `src/rn/` — the React Native app: `native/` (typed bridge wrappers) and `ui/` (shell, tabs,
  screens). See `docs/rn-migration/`.
- `ui/lookup/` — the service-owned overlay: lasso layer, result sheet and the
  OCR + dictionary pipeline (still Compose, hosted in its own window).
- `ui/wanikani/` — the kanji and radical detail panel drawn inside the overlay sheet
  (`WaniKaniDetail.kt`).
- `ui/overlay/` — `OverlayWindowController`, the accessibility-overlay window host.
- `ui/components/` — `KanjiStrip` and `pressScale` used by the overlay result sheet.
- `ui/theme/` — the palette, `ThemePreferences` (the stored dark/light and accent choices the
  overlay, the floating bubble and the RN theme bridge read) and `LauncherIcon` (the launcher entry
  those choices switch).
- `tools/` — `build_jmdict_db.py`, `build_examples_db.py` and `build_rtk_db.py`, which build the
  bundled database assets.
- `ppocr/` — the `ppocr` fast-follow asset pack (only in a bundle build, `-PplayBundle=true`), whose
  `stagePpOcrAssets` task fetches and verifies the PP-OCRv6 Medium model into the pack.
- `docs/` — the historical feasibility study (see `docs/README.md`).

## Privacy

Reading is offline and stays offline. Gaten makes optional network requests only when the reader asks
for them; there are no automatic or periodic fetches:

- **OCR model**, on a Play install, through Google Play's own fast-follow asset pack: Play fetches and
  verifies the files, and Gaten only reads the installed copy — it never downloads the model itself.
  Pressing **Download** in **Settings → Text recognition** asks Play for the pack; if the download
  needs the reader's agreement, Play shows its own confirmation, which names the size and warns about
  mobile data. Nothing is fetched automatically by Gaten, recognition works offline once the files
  land, and they stay in Play's storage rather than the app's backup set. An install Google Play did
  not make has no pack to read and simply reads with ML Kit. See
  [docs/ocr-engines.md](ocr-engines.md).
- **WaniKani**, once a token is connected: connecting and rechecking send the token to
  `api.wanikani.com` for `GET /user` (the one account call, read only for the subscription's level
  entitlement), and opening a kanji sends that character — a radical, its id, a kanji's composition
  the ids of its own radicals — in the request for that one page. `cdn.wanikani.com` is asked only
  for the SVG of a radical that has no character, and `files.wanikani.com` (or `cdn.wanikani.com`) for
  a vocabulary word's recording — a plain file request with no token, made only when you play it. All
  over HTTPS, with redirects refused. The scanned
  sentence, the other words, the screenshot and everything else looked up stay on the device. The other
  account data read is the study progress the Analytics tab shows — the level, the counts per review
  stage, the cumulative reading and meaning accuracy with the subjects the account gets wrong most
  often, and its level history — together with the review availability that same read carries: the
  reviews available now and over the next 24 hours. And when the reader reviews, what is due now:
  `GET /assignments?immediately_available_for_review=true` and the `GET /subjects` behind its ids.
  All of it is from `api.wanikani.com` and kept on this device. The one thing ever written back is a
  review the reader has finished, sent as `POST /reviews` with the assignment's id, the number of wrong
  meaning and reading answers and the time it was finished — from the answers waiting on the device,
  so a review finished offline is sent later; no lesson is submitted through it and nothing else about
  the account is read.
  Nothing is prefetched: with the network gone the saved pages still answer, and nothing else happens.

The WaniKani personal access token lives in app-private storage outside the backup set
(`noBackupFilesDir`), encrypted with an Android Keystore key: it is not in a cloud backup and not in
a device-to-device transfer. It is never logged, never shown again after it is saved, and Disconnect
deletes it along with every cached page, the assignment copy, the answers waiting to be sent and the
review ledger — reporting it if any of that could not be removed.

Of the account itself Gaten reads three things. One is the subscription's level entitlement — plan,
level and expiry — used only to refuse a subject above the account's levels. Another is the study
progress the **Analytics** tab shows: the level, the counts per review stage, the cumulative reading
and meaning accuracy with the subjects it gets wrong most often, and its level history, together with
the review availability that same read carries — all of it as described above. The third is the
review queue, read only when the reader opens it. The cache holds the entitlement and one small
snapshot per connected account (keyed by a digest of that account's token, never the token). The
queues are cut from an on-device copy of the account's assignments — ids, SRS stage and dates, no
subject content — kept so they can be brought up to date by asking only for what changed. Beside it
the device keeps the answers finished but not yet sent (ids, wrong-answer counts and the time, never
what was typed) and a ledger of the last 20,000 reviews WaniKani accepted. All three sit in the same
private folder as the token, outside the backup set, and Disconnect deletes them. What the Analytics tab reads of them is aggregate or
count-only, never a card or a subject row it keeps: the count of a filtered scope, from six
`GET /assignments` requests whose rows are read past and discarded; the review availability above;
one running correct/total pair per subject from `GET /review_statistics`, paged to the end; and one
row per attempt at a level from `GET /level_progressions`, read the same way — the last two kept only
inside that small on-device snapshot. The only write is a review the reader has just answered: one
`POST /reviews` carrying the subject's id and how many times its meaning and reading were answered
wrongly (and the time it was finished). No lesson is submitted through it, and no assignment is changed
in any other way.

Apart from those optional model downloads, nothing else is fetched, and the screenshot never leaves
the device: it stays in memory, is never uploaded, never shared and never written to disk. Reviewing Anki cards changes nothing here either:
it reads and answers cards through AnkiDroid's own local content provider, on the device, and asks
AnkiDroid for every scheduling decision. There is no telemetry and no server of Gaten's own: nothing
about the reader is collected, profiled or sent anywhere, and the Analytics tab draws only the
numbers described above, from WaniKani and from AnkiDroid on this device.

The only notifications Gaten looks at are the accessibility events Android already sends it for a
posted notification, and it reads **metadata only**: whether an incoming call (`CallStyle`, incoming
call type) or a firing alarm (ALARM category with a full-screen intent) was posted, so the lookup
closes for those before their own window appears. No notification title, text or other content is
read, kept, logged or stored. This needs no extra permission; it is a side effect of the
accessibility service's event subscription.

The optional notification-listener access, asked for on the first setup page ("Pause videos
correctly") and offered again under **Settings → Screen lookup**, is separate and is used for one
thing only: reading the active media sessions so the video behind the overlay can be paused and
resumed, and a video that was already paused stays paused. It deliberately reads nothing from the
notifications it is handed, and declining it leaves every lookup feature working (only the
session-based pause gives way to a media key press, which cannot tell a just-paused video from a
playing one).

ML Kit's transport library and ONNX Runtime also declare `INTERNET` for their own analytics and
telemetry backends. Gaten's code never calls those, but while the permission is in the merged
manifest the OS no longer blocks them — removing it would block them, the WaniKani client with it. That is the trade the two features cost, and it is why the permission is
documented here rather than left implicit.

## Credits and licences

- **Gaten** is licensed under the **GNU GPL v3.0 or later** (see `LICENSE`), and is derived from
  [CircleToSearch](https://github.com/AKS-Labs/CircleToSearch) by AKS-Labs. See `NOTICE` for the
  full third-party attribution list.
- **Typeface** — [IBM Plex Sans JP](https://github.com/IBM/plex), SIL Open Font License 1.1; the
  four bundled weights (400/500/600/700) draw every Latin and Japanese string in the app, and the
  licence is bundled with them.
- **Romaji conversion** — [wanakana-kt](https://github.com/esnaultdev/wanakana-kt) 1.1.1, MIT.
- **Dictionary data** — JMdict and JMnedict © Electronic Dictionary Research and Development Group
  (EDRDG), used under
  [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/); see
  <https://www.edrdg.org/>.
- **Example sentences** — the Tanaka Corpus, © Electronic Dictionary Research and Development Group
  (EDRDG), used under
  [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/); bundled with the app as an
  offline SQLite asset and read with no network.
- **WaniKani reference content** — [WaniKani](https://www.wanikani.com/) (Tofugu LLC), read through
  its [public API](https://docs.api.wanikani.com/20170710) under WaniKani's own terms when the reader
  connects a token. Nothing from WaniKani is bundled with the app: each kanji or radical page is
  fetched on request and cached on the reader's device, and Gaten is not affiliated with WaniKani.
- **Remembering the Kanji reference data** — keywords and stories from *Remembering the Kanji* by
  James W. Heisig, and community mnemonics from [Kanji Koohii](https://kanji.koohii.com/), as
  extracted by [Arthur944/remembering-the-kanji-stories](https://github.com/Arthur944/remembering-the-kanji-stories).
  The asset is generated at build time from one pinned revision (`docs/jp-prototype/rtk/DATA.md`)
  and is not committed. **Redistribution rights for this text have not been cleared**; publishing a
  build that bundles it is a release blocker to resolve first.
- **Text detection and bundled recognition** — [ML Kit](https://developers.google.com/ml-kit/terms)
  (Google, ML Kit terms) finds the lines and their boxes and is the default recognizer; its reading
  of a line is also what the optional engine falls back to.
- **Optional OCR (PP-OCRv6 Medium)** — [PP-OCRv6](https://huggingface.co/PaddlePaddle/PP-OCRv6_medium_rec_onnx)
  medium recognition (PaddlePaddle, Apache-2.0) with `ppocrv6_dict.txt` from
  [PaddlePaddle/PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) (Apache-2.0), run on ONNX
  Runtime. Recognition only, and not bundled: a Play install receives it through Gaten's `ppocr`
  fast-follow asset pack (delivered and verified by
  [Google Play](https://developers.google.com/guide/playcore)), and Gaten never downloads the weights
  itself, so only a Play install has them. The attributions are in `NOTICE` and the
  Apache-2.0 text is at `app/src/main/assets/licenses/PP-OCRv6-Apache-2.0.txt`.
