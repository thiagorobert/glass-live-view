# Glass live view

An ordinary Android app (`local.glasscam`) that streams a Google Glass's camera and microphone to one computer on the home network. No root needed.

Written in Java for Android 4.0.3 (API 15) and later, with no libraries. Tried on two Glass Explorer units: Android 4.0.4 (XRR10) and Android 4.4.4 (XE24).

## What it does
- A small HTTP server runs on the Glass while the app's screen is showing.
- **Nothing is captured until a client asks.** The camera is open only while a video or photo client is connected, the microphone only while a sound client is.
- The display says "ready", or a large red "LIVE: camera" / "LIVE: microphone". The red text goes up before the camera or microphone opens; if it can't be shown, the capture is refused.
- **Only the addresses you list can connect.** Without a list it doesn't start.
- Only adb (or the system) can start it, not another app. From version 1.1 you can also let the Glass's camera button start it (below).
- It has no background service and saves no pictures or sound on the Glass. If you switch the button start on, it keeps those start options in its private settings.

It stops on `/stop`, after its time limit (5 minutes by default), at 60 °C, under 20 % battery, when you swipe down or the display goes off, and when you press the Glass's camera button.
A quick press also takes the Glass's normal photo.

## Use
Install, then start it with your computer's address:
```bash
adb install -r glasscam.apk
adb shell am start -n local.glasscam/.MainActivity --es allow 192.168.1.10 --ei timeout 300
```
Other options: `--ei port 8090`, `--es size 640x360`, `--ei fps 15`, `--ei quality 60`, `--ei maxtemp 60`, `--ei minbattery 20`,
`--ez hd true` (the camera runs at 1280x720: the video is halved to 640x360, `/frame.jpg` gives the full size),
`--ez pattern true` (a test picture; the camera and microphone stay off).

Then, on that computer, with `GLASS` as the Glass's address:

| Address | What you get |
|---|---|
| `http://GLASS:8090/video.mjpeg` | live video (MJPEG), e.g. `ffplay -fflags nobuffer http://GLASS:8090/video.mjpeg` |
| `http://GLASS:8090/snap.jpg` | one full-size photo; `?size=preview` for a video frame |
| `http://GLASS:8090/frame.jpg` | the newest video frame, sharper than the video; 1280x720 with `hd`; `?quality=90`. Only while video is running |
| `http://GLASS:8090/audio.wav` | live sound, 16 kHz mono; `?secs=10` for a clip |
| `http://GLASS:8090/play?rate=24000` | POST 16-bit mono sound: the Glass plays it on its own speaker |
| `http://GLASS:8090/status` | time left, camera and microphone state, temperature, battery (JSON) |
| `http://GLASS:8090/stop` | stop the app |

Stop it with adb: `adb shell am start -n local.glasscam/.MainActivity --es cmd stop`.

## Start it from the Glass: hold the camera button
Switch it on once, with your computer's address and a port on which a program of yours listens:
```bash
adb shell am start -n local.glasscam/.MainActivity --es cmd button-on --es allow 192.168.1.10 --ei call 8091 --es token SOMEWORD
```
Then:
- **Hold** the camera button: the app starts and calls your computer. Hold again, or swipe down, to stop.
- **A quick press** still takes the normal photo. The Glass itself decides what a hold is; the Android 4.0.4 unit counts from about a quarter of a second, the Android 4.4.4 unit from half a second.
- It replaces the Glass's own "hold to record a video". `--es cmd button-off` gives that back.
- Nothing runs while you don't use it: Android wakes the app when the button is held.
- If the Glass was asleep with its Wi-Fi off, the display says "connecting..." until the Wi-Fi is back, for at most 45 seconds. Then it calls. While the app runs, the Wi-Fi stays on.

The call is one line of text over TCP, and your program answers `OK`:
```
GLASS 1 SOMEWORD start <serial number>
GLASS 1 SOMEWORD stop <why it stopped>
```
After `start`, connect to `/video.mjpeg` at the address the call came from. The app stops by itself if nobody answers, or a few seconds after your computer disconnects.
The word is sent unencrypted: it keeps other devices on your network from triggering your program by accident, and is not a password.

`adb shell am force-stop` also switches the button off until the app is started again (Android's rule). To wake it without starting the camera:
`adb shell am broadcast -n local.glasscam/.ButtonReceiver -f 32`.

For tests, `--es cmd press` does the same as a hold. With `--ez pattern true` in the `button-on` line it shows a test picture instead of the camera.

From a dark display (version 1.3), the app lights the display and waits until its screen is in front, for at most 5 seconds; only then does it open the camera. If the screen doesn't come up, it refuses.

The button start was tested on Android 4.0.4 and 4.4.4 with `press` and the test picture, and on 4.4.4 also with the physical button and the camera (one view, from a dark display: first picture about 2 seconds after the hold).
On Android 4.4.4 leave `hd` off for a smooth picture: the test picture ran at 14.6 frames/s without it and 8 to 12 with it.

## Longer battery: Wi-Fi off while the Glass sleeps
Android can turn the Wi-Fi off some time after the display goes dark, and on again with the display. Android 4.0 on the Glass has no screen or command for that setting, so the app can change it:
```bash
adb shell am start -n local.glasscam/.MainActivity --es cmd wifi-sleep --ei policy 1
```
| policy | Wi-Fi while the Glass sleeps |
|---|---|
| 2 | always on (what the Glass does if nobody changed it) |
| 1 | off, but on while charging |
| 0 | off, also while charging |

Without `--ei policy` it only says what is set. The answer is on the display and in `adb logcat -s glasscam`.
- It is Android's own setting (`wifi_sleep_policy`). The delay is Android's `wifi_idle_ms`, 15 minutes unless changed (an app can't change that one), plus 2 minutes fixed in Android 4.0.
- While the Wi-Fi is off, the Glass can't be reached from the computer: tap it first. Holding the camera button works from sleep too (tested with `press`, not yet with the physical button).
- From Android 4.2 on, use `adb shell settings put global wifi_sleep_policy N` instead.
- **Close `adb connect` links you don't use** (`adb disconnect ADDRESS`). An open one sends the Glass a packet every second and keeps it from sleeping, whatever this setting says.

## Build
`./build.sh` uses `javac` and three pieces of Google's SDK; its first lines say which and where to put them. It makes a signing key on the first run.
Keep that key: an update signed with another key can't be installed over the app.

## Measured
On Android 4.4.4 over Wi-Fi: 15 frames/s at 640x360, 24 ms typical delay from the app to the computer, about 40 minutes of live video on one charge (estimate from a 2-minute run).

On Android 4.0.4, version 1.1, started with `press` and the test picture: the call reached the computer after 80 ms and the first picture came 0.8 to 0.9 s after that; 14.5 to 15 frames/s.

On Android 4.4.4, version 1.3, test picture, from a dark display: first picture 1.4 s after `press` (4 runs), 2.7 to 3.9 s with `hd` (4 runs).

The same with version 1.2, on Android 4.0.4 and on the cable: first picture 1.1 s after `press` with the Wi-Fi on, 3.3 to 3.6 s from sleep with the Wi-Fi off (4 runs; about 2.5 s of it is the Wi-Fi coming back).
