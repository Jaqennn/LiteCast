<div align="center">

<img src="fastlane/metadata/android/en-US/images/icon.png" width="96" alt="LiteCast icon">

# LiteCast (轻投)

**Free, ad-free casting for Android TVs.** Install it on the TV and cast from an iPhone or an Android phone.

[Download APK](https://github.com/Jaqennn/LiteCast/releases/latest/download/LiteCast.apk) · [Install](#install) · [Undo](#undo) · [FAQ](#faq) · [中文说明](README.md)

</div>

| Home | Video casting | AirPlay / DLNA music |
|---|---|---|
| ![Graphite home screen with AirPlay and DLNA ready](docs/screenshots/home.png) | ![Video overlay with the title and stream quality](docs/screenshots/en-player-video.png) | ![Album artwork with a matching glow and synced lyrics](docs/screenshots/player-music-lyrics.png) |

<details>
<summary>More TV screenshots</summary>

- [Pop-up permission](docs/screenshots/en-home-popup.png) · [Feedback with sample device details](docs/screenshots/en-feedback.png) · [Unreachable video](docs/screenshots/en-player-unreachable.png)
- [AirPlay music](docs/screenshots/player-music.png) · [Music without cover art](docs/screenshots/player-music-no-cover.png)

</details>

## Why

- **The TV's built-in casting wants money**: Chinese-market Sony TVs and others ship with Lebo (乐播), which starts asking for a membership. LiteCast began on a Sony X90J like that.
- **iPhones can't cast to most Android TVs**: screen mirroring only speaks AirPlay.
- **Switching apps doesn't last**: many third-party casting apps want accounts, show ads or cap the time; some are free when installed, then update themselves into a paid plan that allows ten minutes per cast.
- **The usual workarounds don't stick**: uninstalling Lebo's updates or restoring an old version often comes undone with the next system update.

## What LiteCast gives you

- Free, no ads, no account, no time limit; open source
- No membership can appear later: casting stays on your home Wi-Fi, and LiteCast has no server and no account
- iPhone and Android phones alike: AirPlay (mirroring, video, music) and DLNA (the cast button in video apps) run side by side
- Old TVs too: Android 5.0 and later, on TVs, boxes and projectors
- Install once: it waits in the background, starts with the TV, pops up when you cast and closes when you stop
- Leaves the TV alone: no system settings are changed, it runs next to Lebo (if Lebo holds the port, LiteCast picks another one by itself), and uninstalling undoes everything
- One APK, under 10 MB, for every TV, 32- and 64-bit

## What can be cast

| From | How | Works |
|---|---|---|
| iPhone / iPad / Mac: screen mirroring | Control Center → Screen Mirroring → "轻投" | ✅ Picture and sound |
| iPhone / iPad / Mac: AirPlay video | The AirPlay button in Photos, Safari and AirPlay apps | ✅ The TV streams it; the phone can sleep |
| iPhone / iPad / Mac: AirPlay music | Apple Music and other music apps | ✅ Cover, title and progress |
| Any phone: the TV / cast button in video apps (DLNA) | Bilibili, iQiyi, Tencent Video, Youku, live-streaming apps and more | ✅ Mostly |
| Android phones: system screen mirroring (Miracast) | | ❌ Needs system-level Wi-Fi Direct |
| Huawei Cast+, Xiaomi and other vendor casting, Lebo cloud cast, Google Cast | | ❌ Closed or certified protocols |
| DRM content (Netflix, Disney+, the Apple TV app) | | ❌ Only certified receivers; mirroring shows black |

The app decides the quality: DLNA only hands the TV a URL (Bilibili gives third-party receivers 720p at most, Douyin 1080p).

## Supported TVs

- Android 5.0 or later: Android TV / Google TV, Android-based TVs from any brand, boxes and projectors
- Common brands: Sony Android TV / Google TV (X90J, A90J, X90L and others); TVs from TCL, Xiaomi, Skyworth and Sharp, projectors from Dangbei and XGIMI, and boxes such as the Xiaomi box mostly run Android-based systems: if the TV can install third-party apps, it can install LiteCast
- ARM chips (nearly every TV)
- Not supported: Android 4.4 and older; non-Android systems such as Samsung Tizen, LG webOS and the VIDAA system on some Hisense TVs; old TVs that cannot install apps at all. Huawei and Honor smart screens have not been tried
- How to tell: Settings → About shows an Android version, or the TV can install third-party app stores

Tested on the author's Sony X90J (Chinese market, BRAVIA 4K VH2, Android 12) with 0.2.1. Mirroring, AirPlay video and music and DLNA all work alongside Lebo, including Douyin casts at 1080p.

On a Xiaomi MiTV-ANTL0 (Amlogic, Android 5.1.1, API 22), a user verified the AirPlay fix included in 0.3.1. Screen mirroring now stays connected past the first second without exiting or crashing. Please [report your TV](https://github.com/Jaqennn/LiteCast/issues/new?template=device.yml) whether it works or fails.

## Download

[Download LiteCast.apk](https://github.com/Jaqennn/LiteCast/releases/latest/download/LiteCast.apk). On the [release page](https://github.com/Jaqennn/LiteCast/releases/latest) it is the **LiteCast.apk** file under "Assets"; the "Source code" entries are the source, not the app.

If GitHub doesn't open or the download crawls (common in mainland China), try mobile data or another Wi-Fi; use the mirror on Lanzou, [https://wwary.lanzoub.com/b01i5zvujg](https://wwary.lanzoub.com/b01i5zvujg) (code `47il`), which holds the same LiteCast.apk uploaded from the release page (GitHub always has the newest); or let an AI agent install it (below), which falls back to a download mirror and checks the file against the official SHA-256.

## Install

- **USB drive** (no computer, no developer mode, no coding): copy LiteCast.apk to a USB drive and open it with the TV's file manager. If the TV refuses apps from unknown sources, allow that file manager in Settings → Device Preferences → Security & restrictions → Unknown sources (the place differs between brands). On Chinese-market Sony TVs it is simpler: plug in the drive, press 主菜单 (Home) on the remote, open 我的应用 (My Apps) at the top left and start 应用助手 (App Assistant); it lists 轻投 from the drive, then choose 安装 (Install). Sony's 媒体播放器 (Media Player) only shows photos, videos and music, so an empty drive there is normal. If a file manager doesn't show the APK, some TVs hide installers there: open the drive with the TV's own app manager instead.
- **An AI agent**: give a desktop agent that can run commands (Claude Code, Codex, …) the guide in [docs/agent.md](docs/agent.md) (in Chinese) and your TV's IP address; it installs, checks and reports back.
- **adb**:
  ```bash
  adb connect <TV IP>:5555
  adb install -r LiteCast.apk
  adb shell appops set io.github.litecast SYSTEM_ALERT_WINDOW allow   # not needed on Android 5.x
  adb shell am start -n io.github.litecast/io.github.litecast.tv.HomeActivity
  ```

**Updating**: install the new LiteCast.apk the same way; it replaces the old version and keeps the settings. If the TV says the app wasn't installed, an early test build from before 0.2.0 (signed with a different key) is still there: uninstall it first.

Open LiteCast once. For casts to pop up while you are watching something else, allow **Display over other apps** (the home screen has a button for it). From then on it waits in the background and starts with the TV.

## Remote

- Video: ←/→ seek (hold to accelerate), OK play/pause, ↑ cycle speed (hold for 1.0x), ↓/Menu audio & subtitles or show progress, Back hide bar / exit
- Mirroring: Back twice disconnects
- Music: Back exits the screen (AirPlay music keeps playing in the background; DLNA audio stops); play/pause and track controls stay on the phone

## Undo

LiteCast changes no system settings and disables nothing, so uninstalling restores the TV: in the app list select LiteCast (轻投), hold the OK button and choose Uninstall (on Chinese-market Sony TVs: 主菜单 → 我的应用 → 轻投 → hold OK → 卸载); or Settings → Apps → LiteCast → Uninstall; or `adb uninstall io.github.litecast`.

## Compared with other options

| Option | Good | Not so good |
|---|---|---|
| Pay for Lebo's membership | No fiddling | You keep paying |
| Uninstall Lebo's updates, restore an old version | Nothing new to install | Often undone by the next system update |
| Other free casting apps | Install and go | Some want accounts, show ads or cap the time; some turned paid later |
| A TV box or Apple TV | Reliable | Costs money and takes an HDMI port |
| An HDMI cable to a computer or phone | Best picture, no latency | A cable across the room |
| LiteCast | Free and open source, iPhone and Android, runs next to Lebo | No full-screen mirroring from Android phones; you install an APK |

## FAQ

- **Hide Lebo**: it is a system app and can't be uninstalled; "Uninstall updates" only rolls it back to the factory version, which keeps running and tends to update itself again. Disable it instead (on Chinese-market Sony TVs: 主菜单 → 我的应用 → 乐播投屏 → hold OK → 信息 → 停用). It disappears from the app list and from phones' cast lists; re-enable it from the system settings' app list.
- **The phone doesn't list the TV**: phone and TV must be on the same network (guest networks and AP isolation block discovery); turn off the phone's VPN; on an iPhone, allow Local Network for the video app. On a TV with Lebo it can take a few seconds to appear.
- **A cast doesn't show up**: allow Display over other apps, or open LiteCast first.
- **YouTube keeps loading**: with AirPlay video the TV downloads from YouTube itself, so the TV's network has to reach it; screen mirroring works regardless.
- **Mirroring stutters**: use 5 GHz Wi-Fi for the phone and Ethernet for the TV, or lower the resolution in Settings → Advanced.
- **Will it start charging one day?** There is nothing to charge for: no server, no account, casting stays on your network. The code is GPL-3.0, so anyone can carry it on.
- **XGIMI projectors: LiteCast disappears from the phone after a reboot, or after a minute or two**: some XGIMI firmware (confirmed on the Z9X 4K, Android 14, firmware v6.15.58) never starts third-party apps at boot and does not restart their services after the system closes them. Set Settings → Keep LiteCast running to 5 min and LiteCast checks regularly and recovers by itself (made for the XGIMI Z9X, off by default); to skip the wait, open LiteCast once, then press Home. The firmware also stops third-party services about a minute after the app leaves the screen; run `adb shell dumpsys deviceidle whitelist +io.github.litecast` once from a computer, then open LiteCast again. That setting survives reboots, and the automatic recovery needs it too.
- **Do I have to open LiteCast before every cast?** No. It starts with the TV and waits in the background; with Display over other apps allowed, a cast pops up over whatever you are watching.
- **Can I cast while the TV is in standby?** Not yet; turn the TV on first.
- **Android's own "wireless display", or Huawei / Xiaomi / Samsung casting, can't find LiteCast**: those are Miracast or vendor protocols that need system-level access on the TV. On Android phones, use the cast button inside video apps.
- **Is the picture compressed?** Mirroring sends the phone's screen as live video, a little softer than an HDMI cable; with a video app's cast button the TV plays the original stream, at the quality the app allows.
- **4K and HDR?** If the app hands over a 4K stream and the TV can decode it, it plays in 4K; HDR depends on the video and the TV. For mirroring, 1080p is recommended.
- **Gaming?** Mirroring has a little latency: fine for video and photos, not for fast games. The frame-rate cap (60 by default) is in Settings → Advanced.
- **Playback speed, portrait videos?** On-demand videos support speed control via the remote (press ↑ to cycle 1.0x–3.0x and 0.25x/0.5x, hold ↑ to reset to 1.0x) and via DLNA / AirPlay from the phone (disabled for live streams). Portrait videos keep black bars on a landscape TV.
- **One app's casts drop after a while, or it doesn't list LiteCast**: some apps only cast to their own TV apps or block third-party receivers. Try mirroring, and tell us which app.
- **Security**: no account, no data collected. LiteCast only asks for network and local discovery, start at boot, display over other apps (to pop up a cast), a foreground service with its notification (to wait in the background) and keeping the screen on while casting; no storage, camera, microphone, contacts or location. Casting protocols have no password (AirPlay can require a PIN in settings), so use it on your home network only.
- **Feedback**: open Feedback → Diagnostic report on the TV. Photograph each page and include what you did before the problem. The report includes the TV brand, model, Android version and LiteCast version. [Open a GitHub issue](https://github.com/Jaqennn/LiteCast/issues/new?template=bug.yml) or send the photos to the LiteCast author in a private message on social media.

## How it is built

- AirPlay: [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server), based
  on [UxPlay](https://github.com/FDH2/UxPlay). This repository continues its git history; every
  change is marked `LiteCast:` so upstream updates merge cleanly.
- DLNA: the renderer from [puppy-store-cast](https://github.com/leiz56638111-create/puppy-store-cast),
  made tolerant of the sloppy requests real apps send.
- A TV front end written for the remote: home, settings and a full-screen player that opens for a
  cast and closes itself afterwards. The install guides follow the example of [Aerial](https://github.com/pengchujin/aerial-tv).

```bash
git clone --recursive https://github.com/Jaqennn/LiteCast.git
./gradlew assembleDebug        # JDK 21, Android SDK 37, NDK 27.0.12077973, CMake 3.22.1
./gradlew testDebugUnitTest
```

To keep Android 5.x support, Compose stays on 1.9 (BOM 2025.11.01) and Media3 on 1.8. Their newer versions need Android 6.0. Follow the [release process](AGENTS.md) and add release notes to the [Chinese changelog](CHANGELOG.md). The [Chinese README](README.md#从源码构建) describes release signing and CI secrets.

## About

Built with AI (Claude) on top of the open-source projects above, from the author's own idea log.
Sister project: [ShiYing](https://github.com/Jaqennn/ShiYing), a Windows GUI video downloader for
YouTube, Bilibili, X and Douyin with AI Chinese subtitles.

## License

[GPL-3.0](LICENSE). Third-party components: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
Not affiliated with Apple, Sony, Lebo or Dangbei. AirPlay is a trademark of Apple Inc.
