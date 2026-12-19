# Aurender

A Minecraft 1.8.9 mod that records your gameplay **as data instead of video**, then renders it afterwards into a
video at almost any frame rate (60, 600, 960 fps and up), made of real game frames. Nothing has to be guessed
between frames, so fast flicks and arm swings stay sharp. That makes the videos a good source for frame blending
or slow motion in a video editor.

> **Aurender is a modified version of [SubFrame](https://github.com/lukalul/luka-client/tree/main/subframe-ornithe)
> by the luka contributors. It is not the official luka, and it is not affiliated with or endorsed by luka.**
> See [Credits and license](#credits-and-license).

Status: early and in active development. It works, but things will change.

## What it does

- **Record:** press **F6** in a world to start recording and **F7** to stop. A small REC mark shows while
  recording. Auto-record can start a recording for you when you join a world. A recording you forget to stop
  saves itself after an hour (change it with Max recording length).
- **Watch:** open a recording in the viewer to look around it with a free camera and pick the part you want.
- **Render:** turn a recording into a video at the frame rate and resolution you choose. Encoding uses ffmpeg, on
  the GPU when it can (NVIDIA NVENC, AMD/Intel VAAPI) and on the CPU otherwise. Exporting PNG frames works too.
- **Settings page:** everything lives in the OneConfig menu (**Right Shift → Mods → Utility → Aurender**):
  - **Settings:** recording options, the start/stop keys, and advanced encoder options.
  - **Recordings** and **Replays:** your files, newest first. Click one to see its details, double-click (or press
    Open) to watch, render, rename or delete it.

- **Replays:** turn on **Replay buffer** in the settings and press the save-replay key (default **Page Up**) in a
  world to keep the last stretch of play (20 s by default, change it with Replay length) as a replay, like OBS's
  replay buffer. A sound tells you it was saved. The sound of the game, Discord, your mic and your PC is recorded
  with it, so the replay has its audio: on Linux through PipeWire, on Windows through a small helper (see
  [Sound on Windows](#sound-on-windows)).
- **Frame-accurate trim:** in the viewer, **I** and **O** set the in and out point, **,** and **.** step one output
  frame back or forward, **X** clears the trim and **L** loops it. Out points land on the end of the frame on
  screen, so the first and last frame of the video are exactly the frames you stopped on. The trim is saved next to
  the recording and used by Render.

## Requirements

- Minecraft **1.8.9** with the **[Ornithe](https://ornithemc.net/)** Fabric loader
- **[OneConfig](https://polyfrost.org/projects/oneconfig/)** 1.9.5 or newer
- **[Fabric Language Kotlin](https://modrinth.com/mod/fabric-language-kotlin)** 1.14.2 or newer
- **Java 21** or newer
- **[ffmpeg](https://ffmpeg.org/)** on your PATH to render videos (or set its path on the settings page)

The [OneClient](https://polyfrost.org/projects/oneclient/) launcher ships all of the mods above and is what
Aurender is tested on.

## Install

1. Download `aurender-<version>.jar` (or build it, see below).
2. Put it in your instance's `mods` folder, next to OneConfig and Fabric Language Kotlin.
3. Start the game and open the OneConfig menu with Right Shift. Aurender is under **Mods → Utility**.

## Sound on Windows

On Windows Aurender records **only the game's own sound** by default, with Windows' per-program capture (the same API
OBS's Application Audio Capture uses), so nothing else you play ends up in your videos. It needs **Windows 10 version
2004 or newer**. A small helper, `aurender-audio.exe` (source in `mod/native/`), is bundled in the jar and unpacked to
`aurender/bin/` the first time sound is recorded.

- **Other programs on their own track:** Settings → Sound → *Other programs (Windows)*: list `.exe` names separated by
  commas, for example `Discord.exe, Spotify.exe`. They are recorded on the second track (titled "Discord" in the
  video), the game stays on the first one. Empty = only the game.
- **Mic:** *Record mic* records your default microphone on the third track. Switch it off to record only the game.
- The fourth track (Desktop) is silent on Windows.

## For other mods: drawing your own things in recordings

Anything a mod draws on top of the game from its own state (an arrow, a marker) is not in the recording, because
Aurender records what the server sent, not what a mod drew. `dev.aurender.AurenderApi` lets such a mod put its own
events in the file and draw them again when the recording is watched or rendered. It uses only JDK types, so it
can be called with method handles and needs no Aurender jar to build:

- `recording()`: true while a recording is being written.
- `record(channel, bytes)`: puts an event in the recording, stamped with the recording's clock.
- `replaying()`: true while a recording is watched or rendered.
- `replayEvents(channel, windowNs, (ageNs, bytes) -> ...)`: for the frame being drawn, every event of the channel
  that started within `windowNs`. The age follows the recording's clock, so it is right at any frame rate, while
  paused and after a jump. Call it from the mod's own 3D render hook: Aurender replays the game with its normal
  renderer, so that hook runs for replayed frames too.

Files with such events still load in Aurender versions that do not know them (they skip the records).

## Where your files go

Recordings and videos are kept in the game folder:

```
aurender/
  recordings/files/    your recordings (.sfr)
  recordings/videos/   videos rendered from them
  replays/files/       short replays (from the save-replay key)
  replays/videos/      videos rendered from them
  logs/                a log per recording and per render
```

Settings are in `config/aurender.properties`. The settings page reads and writes that file, so you can also edit
it by hand; a few rarely needed options (blending, debug options, raw encoder arguments) are only there.

Watching and rendering load the recording as a world, so leave the world you're in first (the replay manager tells
you when).

## Build

You need JDK 21.

```bash
cd mod
./gradlew build
```

The mod jar is `mod/build/libs/aurender-<version>.jar` (not the `-sources` one). OneConfig, Kotlin and Compose are
only used to compile; nothing from them is bundled.

The code still uses SubFrame's `dev.subframe` package names on purpose, so changes from SubFrame can still be
pulled in easily.

## Credits and license

Aurender is based on **SubFrame**, part of [luka-client](https://github.com/lukalul/luka-client) by the luka
contributors. The original commits are kept in this repository's history. Every change since is in the git
history too.

Aurender is licensed like the original: **GPL-3.0-or-later with additional terms under section 7**. Read
[mod/LICENSE](mod/LICENSE) and [mod/NOTICE](mod/NOTICE). In short: a version you share has to come with its source
code, keep these notices, and, if you change it, use a different name and logo and say it's a modified version
that isn't the official luka.

Minecraft is a trademark of Mojang AB. Aurender is not affiliated with Mojang, Microsoft or Polyfrost.
