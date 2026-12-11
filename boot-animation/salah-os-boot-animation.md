# Salah OS boot animation

Dean has approved the design and timing in this folder. Your job is to put it on the frame. The files are ready, but nothing in the app has been wired up yet.

## What it looks like

1. **Black screen.** The Salah OS logo fades in (arch, the two reflection highlights, and the "Salah OS" wordmark in Cairo).
2. **Logo holds still** while Android finishes booting.
3. **Wordmark fades out** softly over 1 s while the arch stays put.
4. **Arch comes forward** as if you're walking up to a doorway. It barely moves at first and swells fast at the end (real perspective: scale = 1 / (1 − 0.944·p), up to 18×, over 2 s, linear time). The reflections fade as it starts moving.
5. **Arch fades to white** as you reach the opening, the screen goes fully white, then the app opens.

Steps 1–2 are the **Android boot animation**. Steps 3–5 are the **web page** that the app shows first. The last boot frame matches the page's first frame pixel for pixel, so the viewer sees one continuous animation.

## Files

| Path | What it is |
|---|---|
| `bootanimation.zip` | Android boot animation, 1280×800 @ 30 fps, stored (uncompressed). `part0` plays once: black, then the logo fades in. `part1` is a single still frame of the logo, looped until boot completes. |
| `web/boot-intro.html` | The walk-in page. Self-contained (logo SVG inlined, from `salah-os-logo_Standard.svg` in Drive › SalahOS › Logo). Works offline. |
| `web/fonts/cairo-latin-400-normal.woff2` | Cairo for the wordmark (OFL). The app already ships `assets/fonts/Cairo.ttf`, so you can point the page's `@font-face` at that instead and drop this file. |
| `tools/render_bootanimation.py` | Re-renders `bootanimation.zip` from the page with Playwright. Optional `WIDTH HEIGHT` arguments, and `--rotate` for a natively portrait panel. |

## 1. Install the Android boot animation (rooted frame)

**Confirm the panel size first.** Run `adb shell wm size`.
- If it says `1280x800`, use the zip as is.
- If it says `800x1280`, the panel is natively portrait and the boot animation must be drawn rotated. Run `python tools/render_bootanimation.py --rotate` before installing. If the logo then comes out upside down, use `--rotate-ccw` instead.

**Install:**

```
adb root
adb remount
adb shell ls /product/media /system/media          # find where the current bootanimation.zip lives
adb pull /system/media/bootanimation.zip original-bootanimation.zip   # back it up
adb push bootanimation.zip /system/media/bootanimation.zip
adb shell chmod 644 /system/media/bootanimation.zip
adb reboot
```

Use `/product/media` instead if that's where the original lives. For units sold to customers, this has to go into the firmware image (Marvel), not be pushed by hand.

## 2. Wire the walk-in page into the app

`MainActivity` currently starts on the window's own "mark on black" (`R.drawable.window_logo`), then lightens to the page colour and fades the WebView up. The new flow replaces that hand-off:

1. Copy `web/boot-intro.html` into `app/src/main/assets/`.
2. On cold start, load it first:
   `file:///android_asset/boot-intro.html?from=boot&next=<homeUrl()>`
   - `from=boot` skips the page's own logo fade-in, because the boot animation already showed it.
   - `next=<url>` makes the page play once, then `location.replace(next)` while the screen is fully white (at about 4.4 s).
   - If the frame is offline at that moment, the page stays on white until the `online` event fires, so the walk-in never lands on "page not reachable". You will probably want to route this into the existing `goOffline()` / `offline.html` path instead. That decision is yours.
3. Make the first frame match the boot animation exactly:
   - Black window background with **no** separate mark. Otherwise the old `window_logo` will flash between the boot animation and the page.
   - Show the WebView at full opacity as soon as `boot-intro.html` has drawn, instead of the current alpha-0 fade-up.
4. The page ends on white and the app's home page appears after it. The design calls for the home screen to fade in from white (about 1 s, with a slight scale from 1.05 to 1). This works best if the live site does that fade itself when it is opened after the intro.
5. For a warm start or a restart (no Android boot before it), load the page **without** `from=boot` so it plays its own logo fade-in from black.

**Preview it in a desktop browser:**
- Open `web/boot-intro.html` with no parameters. It loops every 9 s, with a placeholder home screen behind it.
- Add `&slow=1` to play it at one-third speed.

## 3. Open straight to the home screen: don't wait for Wi-Fi

**Dean's requirement:** the frame must not sit on a waiting screen at power-up, and it must never visibly reload once Wi-Fi arrives.

**Why this is needed.** The Wi-Fi chip can't connect until Android has loaded its driver and Wi-Fi service, partway through boot. Then it still has to scan, join and get an address. On the MWE (RK3326) that takes from 10 seconds to well over a minute after the screen first lights. Firmware tweaks (fixed IP, fewer services) shave a few seconds, but the frame will never be online the moment it powers on. So the app has to stop waiting for the network.

### What the current boot does

From Dean's video of the MWE bench frame, 11 Dec 2026, `mwe-gecko` around build 33/34:
- Two different logos: one at about 0:06–0:21, then a jump to a smaller one with a bolder wordmark at about 0:22–0:43.
- About **10 s of plain black** (the GeckoView first-paint cover) before the home screen pops in at about 0:53.
- On other boots the app opened its offline pages and showed "Just a moment / Connecting to your saved Wi-Fi."

Commit f001ac8 already keeps the mark up while a frame that has reached the site before waits for Wi-Fi. That is better, but it still **waits**, for up to 2 minutes on the MWE.

### What to build instead

1. **Load the home screen at once, online or not.** For a frame that has reached the site before (`net_done`), load `homeUrl()` immediately at start. Do not hold it behind `waitForNetwork()` / `BOOT_NET_WAIT_MS`. The site is already a PWA:
   - `sw.js` serves the page from its cache when there is no network.
   - The display keeps the masjid's schedule.

   So the frame shows today's prayer times straight from what it saved last time.
   - Check that GeckoView on the MWE registers and uses the site's service worker.
   - If it doesn't, keep an offline copy in the app instead: the last good page and schedule, served through the existing request interception.
2. **No reload when Wi-Fi comes back.** With the page already on screen, don't call `engine.load(homeUrl())` again when the network arrives (`waitForNetwork`, `retry`, `tryHome`). The page refreshes its own data in the background with `fetch` (schedule, weather, Library, settings). The screen updates in place with no navigation, no white and no flash.
   - `PFRefresh` already reloads the site only when nothing is playing, open or alerting. That rule still applies.
3. **The Wi-Fi / "Just a moment" screens only for a real problem (Dean).** They never show on a normal start, and never just because Wi-Fi is still joining. They show only when:
   - the frame has never been set up (`net_done` false and no cached site), or
   - the saved network has really failed after the grace period: Android reports it can't join (wrong password, network gone), or there is still no connection after the 2 minutes, **and** there is no cached home screen to show.

   A set-up frame that is offline keeps its home screen from cache, and the Wi-Fi screens **never come up by themselves**. Instead the owner is nudged with a red dot on Settings (see salah-os-wifi-offline.md), and opens Wi-Fi from there.
4. **With the boot animation:** the walk-in starts as soon as the cached page has drawn (usually a second or two after Android finishes), not when Wi-Fi joins. Point `next=` at the home URL, and let the page come up from cache behind the white.

**Test (on the MWE and an Onn):**
- **Unplug the router, then restart.** The frame must reach the home screen with today's times, without a waiting screen.
- **Plug the router back in.** Weather and anything new must appear without the page reloading.
- **Run the same two checks in Arabic.**

## Timeline (`from=boot`, seconds)

| t | Event |
|---|---|
| 0 | Logo on screen, still |
| 1.0 – 2.0 | Wordmark fades out (ease-in-out) |
| 2.3 – 3.0 | Reflections fade out |
| 2.3 – 4.3 | Arch walk-in (perspective scale 1 → 18) |
| 3.3 – 4.3 | Arch fills to white |
| 4.0 – 5.6 | Full-screen white (opaque 4.3–4.7), then fades |
| ≈ 4.4 | `next` URL is loaded (only when `next` is set) |

All timings scale with the CSS variable `--t`.

## Notes and caveats

- **Do not push this to `main` until it has been tested on a frame.** A push to `main` builds and publishes the APK, and every frame force-updates from it. This work is on the `boot-animation` branch.
- **Blurring inside the arch.** The arch's colour fill is a small bitmap that Illustrator produced when it expanded the gradient mesh. The edges are vector and stay sharp. The fill is soft enough that the upscaling is not visible, but a higher-resolution export would fix it properly if it ever shows.
- **Reduced motion.** The page honours `prefers-reduced-motion`: it shows a simple fade with no walk-in.
- **Colour changes.** The colours are rendered into the boot frames. If the logo changes, re-run `tools/render_bootanimation.py` so the boot and the page stay identical.
