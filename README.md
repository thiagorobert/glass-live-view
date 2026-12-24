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
- **A quick press** still takes the normal photo. The Glass itself decides what a hold is; the Android 4.0.4 unit counts from about a quarter of a second.
- It replaces the Glass's own "hold to record a video". `--es cmd button-off` gives that back.
- Nothing runs while you don't use it: Android wakes the app when the button is held.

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

The button start was tested on Android 4.0.4 with `press` and the test picture. The physical button and Android 4.4.4 are not tested yet.

## Build
`./build.sh` uses `javac` and three pieces of Google's SDK; its first lines say which and where to put them. It makes a signing key on the first run.
Keep that key: an update signed with another key can't be installed over the app.

## Measured
On Android 4.4.4 over Wi-Fi: 15 frames/s at 640x360, 24 ms typical delay from the app to the computer, about 40 minutes of live video on one charge (estimate from a 2-minute run).

On Android 4.0.4, version 1.1, started with `press` and the test picture: the call reached the computer after 80 ms and the first picture came 0.8 to 0.9 s after that; 14.5 to 15 frames/s.
