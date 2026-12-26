# Watch (Vidbox TV)

On the TV the app is called **Watch**; the package (`com.vidbox.tv`) and this repository keep the
name it started with. An Android TV app that browses films and series (catalogue from TMDB) and plays them through the
stream servers [vidbox.wtf](https://vidbox.wtf) uses. A companion web portal lives in `web/`.

Built the same way as «شبکه نمایش خانگی» in `alphadl-tv`: plain Java against the Android framework,
with ExoPlayer (Media3 jars in `libs/`) as the only library, and a command-line build (`javac` → `d8` → `aapt2` → `zipalign` → `apksigner`).

## Layout

```
scripts/build.sh            builds build/VidboxTV.apk
scripts/make-icons.swift    draws the TV home tile and the launcher icon
app/AndroidManifest.xml
app/res/                    banner.png (640x360), icon.png (192x192)
src/com/vidbox/tv/
  Vb.java                   catalogue (TMDB), stream servers, watch progress, watchlist
  VbUi.java                 the shared look: buttons, poster cards, focus, image loader
  VbBrowseActivity.java     Home rows; Movies, TV Shows, Genres, Watchlist, Search grids
  VbKeyboard.java           the Search tab's own on-screen keyboard
  VbDetailActivity.java     one title: facts, buttons, episodes or similar films
  VbPlayerActivity.java     the player
  VbHls.java                reads and checks a stream: whole film, sharpness, measured speed
  VbSubs.java               subtitle files: reading, fetching, machine Persian
  VbAudio.java              fetches and decodes stretches of a stream's sound
  VbSync.java               lays subtitle lines against the sound: does this file belong, and where
  VbSubAuto.java            chooses the subtitles for what is playing
  VbUpdate.java             self-update
  VbNews.java               "Watch was updated" with what is new, once after each update
.github/workflows/build-apk.yml   builds, signs and publishes every push to main
.github/scripts/progress.sh       the "build progress" status on the commit
.github/scripts/notes.sh          checks and publishes the what's-new lines
web/                        companion web portal
```

## The screens

**Browse.** A tab bar (Home, Movies, TV Shows, Genres, Watchlist, Search). Home is a page of rows,
each a title and a line of cards: Continue watching, trending films and series, in cinemas now,
four streaming services, top rated. Each row loads on its own, so one slow list does not hold up
the page. The other tabs are a seven-column poster grid that loads more as you go down. Genres has
a Films/Series switch followed by that kind's genres. Search has the app's own keyboard (English or
Persian letters); results follow the typing.

**Detail.** Poster, a line of facts, the overview, and the buttons: Play (or Resume from where you
stopped), Start over, Add to watchlist. A series shows its seasons and a list of episodes,
each marked watched or with its resume time; Play picks up the episode you were on, or the next one
if you finished it. A film shows a row of similar films.

**Player.** See below.

### Focus and the remote

The look is «شبکه نمایش خانگی»'s: deep navy, slate text, sky-blue accent, the Vazirmatn font
(`app/assets/fonts`). A button turns white with dark text when focused; a poster card gets a
white ring, grows slightly, and its title turns white and scrolls if it is too long to fit.

Behind the browse page is the focused title's picture as a soft, dark wash of its colours. The
TV's graphics chip is weak, so this is one tiny image stretched over the screen (which blurs it
for free) and darkened by a colour filter in the same draw: no blur effect, no translucent layers.
Moving around Home with it measured 19 ms a frame at the median and 24 ms at the 99th percentile.

- The page moves only when it has to: a row already in full view leaves it still, one below comes up
  just enough, one above comes down just enough. Two whole rows fit under the tabs. Sideways the same.
- Holding OK on a title in Continue watching or the Watchlist takes it out (after a question).
- Up from the first row or the top of a grid reaches the open tab.
- Back from a page goes to its tab; Back on a tab goes to Home; Back on the Home tab leaves the app.
- In the player (the same controls as «شبکه نمایش خانگی»: a floating bar with round buttons):
  Left/Right seek straight away (faster while held), OK pauses. With the bar up, Left/Right move
  along the buttons (previous episode, −10 s, play/pause, +10 s, next episode, then subtitles,
  speed, “Problem?”), Up reaches the seek line, Back hides the bar, and Back again leaves the player.

## How playing works

The viewer never chooses a server or a subtitle file. The player finds both by measuring, and
changes them by itself when they turn out wrong. The numbers below were measured on real streams
(December 2026), not assumed.

### Finding the stream: a race

The stream servers (`Vb.SERVERS`, 58 of them) are web pages with their own players. Most are dead
for any given title, and which ones work changes by the day, so nothing is taken from the list's
order. On Play:

1. **Three pages at a time are opened out of sight**, side by side (a WebView lying under another
   stops working), with sound impossible (`setMediaPlaybackRequiresUserGesture(true)`). A page
   that asks for an HLS playlist or a film file has given its stream; a page silent for 6 s after
   its first 9 s, or with nothing after 24 s, is closed and the next server takes its place.
   Servers that worked for this title, then ones that have answered silently before, go first
   (`Vb.scoutOrder`).
2. **Every stream is checked before it is believed** (`VbHls.check`): the playlist is read, a live
   stream, a clip under two minutes, or one shorter than 60% of the title's runtime is refused; the
   rendition the screen can show is found; the start of a piece is downloaded, to see that it is
   video a player can read (some servers wrap theirs in a picture file) and how fast it comes.
   That piece must hold **a picture**: some servers' pages ask for the sound and the picture as two
   playlists, and the sound alone looks like a whole film (seen 2026-12-25, Cinezo).
   Then it is **listened to** (`VbAudio.listen`): a piece from inside the film is decoded, and a
   stream with no sound track, or one silent in three places, is refused (some servers' playlists
   carry the picture alone). The player checks once more that it has sound this TV can play. A
   stream without sound is only played when no server has one with it.
3. **The first stream that passes plays**, in ExoPlayer (Media3, `libs/`), with the headers its
   page sent. On the test device a film starts 6 to 9 s after Play. Scouting goes on until one
   more good stream is in hand as a spare.
4. **The address that played is kept** for eight hours. The next Play of that film or episode
   checks it first (0.4 s) and starts from it in about 2 s, without waiting for any page.

While it plays, the player watches itself: a stall of 15 s with a spare in hand (30 s without),
three stalls in three minutes, an error, or sound going on for 5 s without a new frame on the screen
(that server is not tried again for this title), and it moves to the spare, or races again, from the
same moment. A stream that fails is forgotten and its server pushed back for six hours.

Only if nothing is found this way are the pages opened one at a time and clicked, as the app did
before (40 s each); a server that needs a click, or plays only in its own page, is reached there.

### Subtitles: checked against the film's sound

A subtitle file is timed for some copy of the film, and names say little: a file may be a minute
out, made for another frame rate, or belong to another film. Servers' “own” tracks are often
just such a file. So nothing is trusted on its name or its source (`VbSubAuto`):

1. Candidates are collected: the stream's own tracks, and up to twelve English and twelve Persian
   files from OpenSubtitles (public Stremio add-on, by IMDb id).
2. **A stretch of the film's sound is fetched** from the stream itself (two and a half minutes
   from the middle, the lightest rendition, a few seconds' work) and decoded (`VbAudio`).
3. **Each file is laid against the sound** (`VbSync`): where there is speech (the voice band of
   what is the same in both channels, less what differs) there should be lines. Every shift up to
   three minutes either way, and the two usual frame-rate stretches, are tried. A file that
   belongs shows one clear best place, and is moved there; one that does not shows none and is
   dropped. Measured: files that belong score 7.5 to 11 (and 2.3 to 3.2 on the second measure),
   also when 58 s out; another film's files stay under 5.8 and 2. The bar is 7 and 2 for a file
   that lies nearly right, 9 and 2.5 for one that must be moved far or stretched.
4. If the answer is not clear, another stretch from elsewhere in the film is fetched, up to four;
   a file must then fit at the same place in all of them.
5. English is the best file that fits; Persian the best Persian file that fits, and only if none
   does, the fitted English translated by machine line for line. Nothing is shown before it has
   passed. The answer is kept for that copy of the film, so the second time it is there at once.

The Subtitles button only chooses what is shown: Off / English / فارسی / both, and text size.
There is nothing to time by hand.

### When it is still wrong

“Problem?” on the bar asks one question: the picture stops or looks poor (plays another stream
from the same moment), the subtitles are wrong (sets those files aside for this title and chooses
again), or this is not the right film (drops this stream for good and finds another).

### Testing on a device

```bash
adb shell am start -n com.vidbox.tv/.VbDetailActivity --el id 27205 --es type movie --ez play true
adb logcat -s Vidbox
```

The log names every server looked at and why it was dropped, what each stream measured, and every
subtitle candidate's score. `--es probe <n>` plays from server `n` of `Vb.SERVERS` only, the old
way; `--es probe l` skips the race; `--es probe x` breaks the stream after 40 s, `--es probe v` takes
its picture away after 20 s, to see the move to another.

## Build and install

Needs the Android SDK build-tools and platform, JDK 17, and `adb`.

```bash
scripts/build.sh
```

The result is `build/VidboxTV.apk`, version `dev`, signed with `keystore/debug.jks` (created on
the first build, not in git).

```bash
adb install -r -i com.vidbox.tv build/VidboxTV.apk
```

`-i com.vidbox.tv` records the app as its own installer, which is what lets it update itself
without a confirmation.

## Releases and self-update

Every push to `main` runs `.github/workflows/build-apk.yml`: it builds version `1.0.<run>`
(versionCode `1000 + run`), publishes the APK to the `latest` release, then commits `version.json`.
While it runs, the commit carries a “build progress” status with a percentage and the time left.

The build is signed with the key in the repository secrets `VB_KEYSTORE_BASE64`,
`VB_KEYSTORE_PASSWORD`, `VB_KEY_ALIAS` and `VB_KEY_PASSWORD`. Android only installs an update
signed with the same key as the copy it replaces, so without those secrets the workflow signs with
a throwaway key and warns that the build cannot update an installed app.

The app reads `version.json` from `main` each time its main screen comes to the front (at most
every three minutes). When it names a newer build the app shows what is new in it and asks: Update
or Later (it asks again after an hour). On Update it downloads and installs it behind a box that
shows the progress, and only while the main screen is there, never during a film. The first time, Android shows its own confirmation and asks to allow
this app to install apps; after that it is silent. Installing closes the app, and Android does not
let it reopen itself, so the box says to open it again. The installed version
is shown at the right end of the tab bar. A local `dev` build never updates itself.

### What's new

Every update tells viewers what it brings: the update question shows the lines of
`app/assets/whats-new.txt` (as `notes` in `version.json`) before installing, and the first time Watch
is opened after an update, however it was installed, it shows them once (`VbNews.java`; a fresh
install shows nothing). **Rewrite that file with every push that changes the app:**

- one to five short lines in plain English, about what viewers will notice, nothing technical;
- always at least one; when there is nothing worth telling, "Small bug fixes.";
- only what is new since the last release;
- set the date in the `#` line as well, so that the same line can be used twice in a row.

If `src`, `app` or `libs` changed since the last release and the file did not, the workflow stops at
its first step and publishes nothing (`.github/scripts/notes.sh`). A push of the notes alone does
not publish.

## Icon and TV tile

Same look as the owner's other TV apps: the name in white Helvetica Bold on a navy gradient over a
cyan bar. Redraw them with:

```bash
swift scripts/make-icons.swift
```

## Companion web portal

```bash
python3 web/server.py 8080
```

Then open <http://localhost:8080>.
