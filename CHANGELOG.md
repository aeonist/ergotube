# Changelog

What changed in each ErgoTube build, newest first. Release APKs are on the [Releases](https://github.com/aeonist/ergotube/releases) page. The reasoning behind every change, and how it was checked, lives in [`docs/DECISIONS.md`](docs/DECISIONS.md).

Builds are numbered by `versionCode`. A release tag or APK name that contains `buildNN` is what the in-app update banner compares against.

## Build 46 · 1.3.5 · 4 Dec 2026

- **Background playback keeps going.** With the screen off, music no longer stops after a song or drops out of the notification: the player keeps the notification, showing the next song while it is looked up, and keeps the phone awake until it starts. Videos in the background move on to the next one the same way.
- **Pause stays put.** After a video had ended once, Pause on the remote or in fullscreen could send the next video back to the start. Now it just pauses.
- **Downloads survive a dropped connection.** When mobile data drops or Wi-Fi hands over to mobile, a download waits for the network and continues from where it stopped, instead of failing.

## Build 45 · 1.3.4 · 2 Dec 2026

- **Works behind a VPN when signed in.** When YouTube refuses a connection as a bot («Sign in to confirm you're not a bot», common with a VPN), video and music try once more with your account. If that fails too, the app says the VPN is the likely cause instead of «Something went wrong».
- **Music stops instead of skipping everything.** On a bot check or a dead connection the music player no longer runs through the whole list marking songs unavailable: it stops on the current song and says why. On a weak network it quietly retries once first.
- The mini-player no longer shows «pause» on a song that never started.
- The **Daily mix** collage shows one cover per artist, no repeated pictures.

## Build 44 · 1.3.3 · 2 Dec 2026

- **Up next card.** When a video ends with autoplay on, a card counts down 5 seconds to the next video. Tap it to play now, or tap the cross to stay on the video that ended. Seeking, replaying or opening another video cancels it.

## Build 43 · 1.3.2 · 25 Nov 2026

- **Downloads start on mobile data.** A download used to wait for Wi-Fi unless you found the switch in Settings; now it starts on any connection. Settings → Downloads still has «Download over Wi-Fi only» if you want to save mobile data.
- Fullscreen sides show the **shimmering light** again (in night tones), instead of Build 42's plain black.

## Build 42 · 1.3.1 · 24 Nov 2026

- Fullscreen video has **plain black sides**, like YouTube. On screens longer than 16:9 the glow from bright video edges no longer shows up as white bars.
- **Zoom to fill sticks.** Stretch one video to the edges and the next fullscreen videos open stretched too, until you pinch one back. A stretched picture is held at the centre, and a zoomed one snaps to the centre line as you drag it near.
- **Smoother pull-down.** The video and music players follow the finger on screen wherever you grab them, lists included, then glide on at your speed and blur away. The screen below fades in as a still picture and the real one, with the mini-player, takes over once the page is gone, so nothing heavy lands mid-motion.

## Build 41 · 1.3 · 24 Nov 2026

- Music has its own dock while you are in it: **Video · Search · Library · Listen**.
- **Listen** is built from the bottom up: a big Daily mix by the thumb with play and shuffle at the hand edge, a wide My jam button, and a jam shelf that switches between Music and all of Home.
- **Library** opens with a shelf of four sections: Favourites, Downloads, On this phone and Playlists.

## Build 40 · 1.2.1 · 23 Nov 2026

- Favourites opens from Music and Mine. Music hearts, saved videos and the signed-in YouTube Music account’s liked songs share one list. Settings → Music can split it into Music and Video. A recording saved twice appears once in the combined list.
- Music opens with Favourites, On device, Playlists and Search music. Local files and completed audio downloads have their own filters. The music heart records an explicit favourite.
- The music player buffers the beginning of the next two songs in queue order. Search in Music opens song results. Video search opens from video sections.
- Home retains the loaded feed, filter and scroll position across a visit to the player. A second tap on Home scrolls to the top.
- Music and video follow a downward drag and continue moving after release. The screen underneath is visible during the gesture.
- Fullscreen video on a screen longer than 16:9 no longer has pale bars at the sides in the light theme: fullscreen is lit in night tones, as Shorts are.
- Pinching a fullscreen video sticks the picture to the left and right edges of the screen, with a light tick. Pinch further to zoom past it.

## Build 39 · 20 Nov 2026

- Home and channel pages: the buttons at the bottom sit in **three evenly spaced rows** (the Music ear, the chips or Subscribe and the bell, the dock). On a channel page, **Subscribe and the bell** have a row of their own above the tabs.
- The **dock sits lower**, closer to the bottom edge, with a little air under it, and the gaps between the rows above it are even.
- **Pull the video player down from anywhere** on its page: the video, the remote, the buttons, the description or the list (a list scrolls first and pulls from its top). Let go far enough, or flick down, and it **blurs away into the mini-player**; otherwise it sharpens back. How far is enough depends on the room left below your finger, so a pull from the remote near the bottom works too.
- The **music player closes the same way**, from anywhere, on the lyrics and queue pages too. The music keeps playing in the dock line.
- **«As music» under a video** now continues the song from the same second, and the video stops exactly when the song starts. Play while it is still loading no longer restarts it from the beginning; if the song can't be found, the video simply keeps playing.
- **Tapping the song that's already playing** in an album, playlist, Favourites or search results no longer restarts it: it just keeps going (or resumes if paused).
- **Videos start sooner.** When you press a card, ErgoTube fetches the start of the file and opens the connection to the video server early; the first Short in the Shorts tab gets the same head start.
- test6: collapsing no longer stutters: the page leaves at once and blurs away over the feed while the mini-player comes in (no empty frame, no double blur)

## Build 38 · 16 Nov 2026

- Full screen: dragging along the timeline always moves the marker at **one third of your finger's speed**, slow or fast, so you can land on the exact moment. The marker starts where it is.
- Full screen: the elapsed / total time sits at the start of the timeline, on the bottom edge, like YouTube's.
- Channel pages show the **@handle, subscriber count and number of videos** under the name.
- A **bell** next to Subscribe on the channel page turns on notifications about the channel's new videos.

## Build 37 · 14 Nov 2026

- The interface defaults to English. Hand & look offers English, Russian, and the phone language.
- **Account** is immediately left of **Settings** in **Mine**.
- **Support the author** is immediately left of **Music** in Settings.

## Build 36 · 14 Nov 2026

- Channel pages switch between **Home, Videos, Shorts, Live, Playlists** (and Podcasts, Releases, Courses where a channel has them). The switch sits at the bottom, under the thumb.
- English first: «Support the author» lists card and PayPal first and the Russian payment page last; a Russian interface keeps the Russian page on top.

## Build 35 · 14 Nov 2026

- The app is now **`app.ergotube`** and is signed with ErgoTube's own release key.
- ⚠️ Android treats it as a new app: it installs next to the old ErgoTube (`app.freshtuber`) instead of over it. Sign in again and uninstall the old one by hand. Every later build updates over this one.

## Build 34 · 14 Nov 2026

- **Support the author** card in Settings: CloudTips (Mir, SBP) from Russia, lava.top (card, PayPal) from abroad, and USDT on TON or TRC20 with a network warning. Tap to copy; on TON a wallet app opens.

## Build 33 · 13 Nov 2026

- In the music player the light around the cover **breathes with the song**: brighter on loud passages, a short flash on a bass kick. It listens inside the app's own player, so no microphone permission. Switch: Settings → Energy → «Background to the music».

## Build 32 · 13 Nov 2026

- Fullscreen: no timeline while the video simply plays; seeking glides slower than the finger from where the handle is, and a quick sweep still crosses the whole video.
- Lists read top to bottom by default, the music queue included (one switch in Hand & look).
- Mini-player play/pause moved to its top left corner.
- Music: delete a song from the phone, downloads and phone files alike.
- New «YouTube-style controls» for the portrait player and a switch that hides the Music ear on Home.
- The update banner reads the build number from a release's tag, title or APK name and checks on every start.
- Search chips fold away softly with the finger.

## Build 31 · 12 Nov 2026

- Background light without edge stripes: pictures are mirrored at their edge and blur smoothly down to their mean colour.
- The feed light follows the row you last swiped sideways and waits for pictures to load.
- Music: previous/play/next at the thumb edge of the remote, a taller big view with shuffle and three-state repeat, lyrics and queue as whole pages.

## Build 30 · 12 Nov 2026

- **Precise fullscreen seek**: the timeline zooms to 12% of the video (45 s to 5 min), so the handle runs two to three times slower; lifting the finger above the bar makes it five times finer.
- The fullscreen corner fan is about 10% smaller.

## Build 29 · 12 Nov 2026

- **Every appear and hide goes through a blur**: sheets, dock, mini-player, tiles, banners, chips, the pad, fan items and the music cover come into focus and blur away. Nothing slides.

## Build 28 · 12 Nov 2026

- One **Music** page with labelled jam rows and a single «Favourites» library.
- Heart instead of «Add to library», a seven-button music remote with cover, lyrics and queue in one place.
- Music / Video switch in Search, and a «Music in the app» switch that removes music entirely.

## Build 27 · 12 Nov 2026

- Two-row portrait remote that fits folded phones; Back always leaves the player.
- Quiet reconnect after network drops, faster Shorts start, a springier card fan.
- Music downloads saved as tagged files in `Music/ErgoTube`; «My jam» first; duplicate cleanup.
- Update banner for new GitHub releases.

## Build 26 · 11 Nov 2026

- Fullscreen fan buttons no longer overlap; elapsed time hides with the other controls.

## Build 25 · 11 Nov 2026 — ErgoTube Music v2

- A music mode in the same liquid light: «Listen», a player lit by the cover, lyrics, a three-layer queue, one library for phone files and YouTube songs, and the song line inside the dock.

## Build 24 · 9–10 Nov 2026

- Pull to refresh, bottom-up lists with a traditional option, a mirrored dock.
- Audio-only background button, finer timeline scrubbing, Previous in Android media controls, Subscribe next to the channel name.
- English, Russian or system language on Android 13+. Faster Shorts start; Home scrolls to the top on tap.

## 1.2 «liquid» test builds · 5 Nov 2026

- **Liquid light** design: the background takes soft light from the picture on screen.
- Cloud-sofa logo across the app, launcher and notifications.
- One network request before playback (about 0.3 s instead of 2–3 s), quality chosen by connection speed.
- Foldable layouts, the classic YouTube look as an option, SponsorBlock segments on the timeline.
- Pinch to zoom, compact quality palettes, selectable descriptions with working links and timestamps, PiP headphones action.

## 1.1 · 4 Nov 2026 — the dock

- The radial menu is replaced by a **hand-side bottom dock** and bottom bars on every screen. Every fixed control sits below 55% of the height (`ReachRuleTest`).
- Hold-and-flick card fan, portrait player with the pad under the thumb, fullscreen corner fan.
- 1.1.1: no on-screen Back buttons, compact headers, chips that hide on scroll, a draggable floating mini-player, Shorts timeline.

## 1.0.0 · 3 Nov 2026 — stages 6 to 8

- Local subscriptions with background RSS checks and notifications, bottom search.
- Complete settings, themes and recoverable errors.
- Persistent downloads with pause, resume, retry and delete; artwork, captions and metadata on the phone; offline playback.

## Stages 1 to 5 · 1–3 Nov 2026

- Project skeleton, Google sign-in without Play Services, account feeds, the video page, comments, Shorts, DeArrow and Return YouTube Dislike.
- Player with background playback, picture-in-picture, mini-player and SponsorBlock.
- The first one-handed navigation: a radial menu calibrated to the user's thumb (later replaced by the dock).
