**English** | [简体中文](README.zh-CN.md)

# StreamX

An experimental fork of the Telegram Android client [Nagram](https://github.com/NextAlone/Nagram), focused on **media playback experience**.

> Experimental software. Stability is not guaranteed; features may be rewritten or reverted at any time.

## Features & Experience

- **No SDR overexposure on HDR screens**: Fixes HDR-capable phones treating regular videos as HDR, which washed out brightness and distorted colors. True HDR videos still play in HDR.
- **Play instantly while downloading**: Videos stream by default without waiting for the download to finish. Files that cannot be streamed fall back to downloading first, and embedded videos in Motion Photos can be played directly.
- **4K videos fit right away**: Fixes 4K or landscape videos opening zoomed in with bottom subtitles pushed off-screen. They open at the right size without repeated pinch-to-zoom.
- **Smoother playback, less heat**: Switches to a newer player engine to fix playback crashes, freezes, and missing audio at the start of some videos. Lower background scanning overhead keeps long viewing sessions cooler.
- **Seek before download completes**: Seek to parts of an online video that are not downloaded yet. Scrubbing back and forth lands where you release, without getting stuck, jumping back to the start, or restoring the wrong position after reopening.
- **Persistent progress bar**: A toggle at the top of the video player's three-dot menu keeps the progress bar visible while watching videos. Regular GIFs still auto-hide as before.
- **Adjustable progress bar opacity**: A slider in the three-dot menu (20%–100%) dims or restores the progress bar in real time, and saves your setting when you let go.
- **A-B loop**: Also at the top of the three-dot menu. Turn it on to show the loop button on the bottom bar: tap once to set point A and again to set point B to loop the range, and turn it off to clear and reset. Works independently of the persistent progress bar.
- **Uninterrupted menu controls**: Toggles use checkmarks on the right and switch instantly without closing the menu. Dragging the slider inside the menu will not get hijacked by vertical scrolling, and labels and toasts follow your system language.

The only mainline branch is `dev`: **dev is the single source of truth**, and all other branches and snapshots are temporary.

## Upstream & License

- Based on Nagram (whose upstream is Telegram for Android)
- Not an official Telegram client and not affiliated with Telegram
- Licensed under **GPL-3.0**; see [LICENSE](LICENSE)
