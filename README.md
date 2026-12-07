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
  VbDetailActivity.java     one title: facts, buttons, episodes or similar films
  VbPlayerActivity.java     the player
  VbSubs.java               subtitles: the stream's own, fitted files, machine Persian
  VbUpdate.java             self-update
.github/workflows/build-apk.yml   builds, signs and publishes every push to main
.github/scripts/progress.sh       the "build progress" status on the commit
web/                        companion web portal
```

## The screens

**Browse.** A tab bar (Home, Movies, TV Shows, Genres, Watchlist, Search). Home is a page of rows,
each a title and a line of cards: Continue watching, trending films and series, in cinemas now,
four streaming services, top rated. Each row loads on its own, so one slow list does not hold up
the page. The other tabs are a six-column poster grid that loads more as you go down. Genres has
a Films/Series switch followed by that kind's genres.

**Detail.** Poster, a line of facts, the overview, and the buttons: Play (or Resume from where you
stopped), Start over, Add to watchlist, Server. A series shows its seasons and a list of episodes,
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

- Up from the first row or the top of a grid reaches the tabs.
- Back from a page goes to its tab; Back on a tab goes to Home; Back on the Home tab leaves the app.
- In the player (the same controls as «شبکه نمایش خانگی»: a floating bar with round buttons):
  Left/Right seek straight away (faster while held), OK pauses. With the bar up, Left/Right move
  along the buttons (previous episode, −10 s, play/pause, +10 s, next episode, then subtitles,
  speed, server), Up reaches the seek line, Back hides the bar, and Back again leaves the player.

## How playing works

The stream servers are web pages with their own players, made for a mouse. Shown as they are on a
TV they sit paused and muted waiting for a click, the remote does nothing useful, and adverts open
over them. So the player opens the server's page out of sight in a WebView, taps the middle of it
(many wait for a click), and blocks advert hosts, pop-ups and any attempt to navigate away. Once
the page's `<video>` element has a film in it (longer than two minutes, so not an advert), only the
picture is shown, full-screen, and that element is driven from the app: play, pause, seek, speed,
and the position saved every five seconds for Resume.

### Native playback (ExoPlayer)

The page is only needed to find the stream. The first HLS playlist (or film file) it asks for is
handed, with the headers the page sent, to ExoPlayer (Media3, `libs/`), the same player
«شبکه نمایش خانگی» uses. The page's own video is then muted and paused, and the picture comes
from ExoPlayer on its own surface: the TV's hardware decoder, the best rendition the connection
carries (it starts at the top instead of climbing up from the lowest, as the pages' web players
do), and up to three minutes read ahead. The Server button shows the height being played
(“1080p”). A playlist under two minutes is an advert and is skipped. If ExoPlayer cannot play the
address within 15 seconds, or fails later, the page's own video plays it as before. `--es probe 0w`
forces the page's video, to compare.

### Subtitles

The servers' own subtitle menus are hidden with the rest of their pages, so the app draws its own
(`VbSubs.java`), in a box inside the page over the picture, timed by the video's own clock.

A subtitle file found on the internet is timed for some copy of the film, and for another copy it
is seconds or minutes out, so no downloaded file is trusted on its name. The timing known to be
right is the stream's own: most servers carry subtitle tracks for the very file they play (VidLink
has sixteen languages; English, no Persian). So:

- **English** is the stream's own track, read from the page's video element. Nothing to adjust.
- **Persian** is the stream's own if it has one. Otherwise files from OpenSubtitles (through the
  public Stremio add-on, by IMDb id) are tried, and one is used only if its lines start at the same
  moments as the stream's English lines, up to one shift and one stretch, which `VbSubs.align`
  measures; a file that does not fit is skipped. If none fits, the English track is translated by
  machine, line for line, so it keeps the stream's timing exactly; the button then says
  “(machine)”. A translation is kept on disk, so a film is translated once.
- Only when a server carries no track at all is a downloaded file shown without that check; the
  Subtitles button then says “unchecked”, and the panel can move its timing (Earlier / Later /
  Reset), take another file, or play from a server that carries subtitles (from the same
  moment). The app remembers which servers carry subtitles and, while subtitles are on, tries
  those first. Subtitle files the page itself fetches (`.vtt` / `.srt` named for English or
  Persian) count as the stream's own, so they are found even while ExoPlayer plays.

The Subtitles panel sits in a corner: Off / English / فارسی / both, text size (Small to Extra
large, kept for every film), timing, another file, and what is being shown and why. Lines that
only describe a sound are left out.

To check timing on a device, play with `--es probe 0c`: the log then has a `SUB` line every second
with the film's clock and the text on screen, to compare with the stream's cue times.

### Choosing the server

`Vb.SERVERS` holds the 35 servers movies7to.net lists, in its order (VidEasy first), then the
seven the app had before that the site does not list, then sixteen players from the owner's
list of sites (VidSrc.sh, Viduki 1–4, Vidly, VidJoy, AnyEmbed, 123Embed, Vumeto, VidSrc.rip,
VidSrc.nl, and mirrors of VidFast, VidRock and Vidrift). That order is only where they start: the app
measures each server while it plays and ranks them (`Vb.serverPenalty`) by, in this order of weight,

1. **smooth playback**: the share of watching time spent stuck loading (not counting the moments
   after the start or a seek), and how fast it starts;
2. **quality**: the picture height it played at (1080p and up best);
3. **subtitles of its own**, while subtitles are on.

A server not tried yet sits between the known good and the known poor ones, so it gets a chance.
The Server button lists them best first, each with what has been seen of it
(“1080p · smooth · subtitles”). A server that fails is pushed back for six hours and then
gets another chance. If a page gives no video within 40 seconds, or the video stalls for 30, the
next server takes over from the same position. The Server button offers “Automatic” (the default)
or pinning one server to be tried first.

To see how each server does on a device, start a title with one server only and read the log:

```bash
adb shell am start -n com.vidbox.tv/.VbDetailActivity --el id 27205 --es type movie --ez play true --es probe 0
adb logcat -s Vidbox
```

`probe` is the server's index in `Vb.SERVERS`; the log says `PROBE 0 OK …` or `PROBE 0 FAIL …`.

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
every three minutes). When it names a newer build the app downloads and installs it without
asking, behind a box that shows the download's progress, and only while the main screen is in
front, never during a film. The first time, Android shows its own confirmation and asks to allow
this app to install apps; after that it is silent. Installing closes the app, and Android does not
let it reopen itself, so the box says to open it again. The installed version
is shown at the right end of the tab bar. A local `dev` build never updates itself.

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
