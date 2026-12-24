# Glass live view

An ordinary Android app (`local.glasscam`) that streams a Google Glass's camera and microphone to one computer on the home network. No root needed.

Written in Java for Android 4.0.3 (API 15) and later, with no libraries. Tried on two Glass Explorer units: Android 4.0.4 (XRR10) and Android 4.4.4 (XE24).

## What it does
- A small HTTP server runs on the Glass while the app's screen is showing.
- **Nothing is captured until a client asks.** The camera is open only while a video or photo client is connected, the microphone only while a sound client is.
- The display says "ready", or a large red "LIVE: camera" / "LIVE: microphone". The red text goes up before the camera or microphone opens; if it can't be shown, the capture is refused.
- **Only the addresses you list can connect.** Without a list it doesn't start.
- Only adb (or the system) can start it, not another app.
- It writes no files and has no background service.

It stops on `/stop`, after its time limit (5 minutes by default), at 60 °C, under 20 % battery, when you swipe down or the display goes off, and when you press the Glass's camera button.

## Use
Install, then start it with your computer's address:
```bash
adb install -r glasscam.apk
adb shell am start -n local.glasscam/.MainActivity --es allow 192.168.1.10 --ei timeout 300
```
Other options: `--ei port 8090`, `--es size 640x360`, `--ei fps 15`, `--ei quality 60`, `--ei maxtemp 60`, `--ei minbattery 20`.

Then, on that computer, with `GLASS` as the Glass's address:

| Address | What you get |
|---|---|
| `http://GLASS:8090/video.mjpeg` | live video (MJPEG), e.g. `ffplay -fflags nobuffer http://GLASS:8090/video.mjpeg` |
| `http://GLASS:8090/snap.jpg` | one full-size photo; `?size=preview` for a video frame |
| `http://GLASS:8090/audio.wav` | live sound, 16 kHz mono; `?secs=10` for a clip |
| `http://GLASS:8090/status` | time left, camera and microphone state, temperature, battery (JSON) |
| `http://GLASS:8090/stop` | stop the app |

Stop it with adb: `adb shell am start -n local.glasscam/.MainActivity --es cmd stop`.

## Build
`./build.sh` uses `javac` and three pieces of Google's SDK; its first lines say which and where to put them. It makes a signing key on the first run.
Keep that key: an update signed with another key can't be installed over the app.

## Measured
On Android 4.4.4 over Wi-Fi: 15 frames/s at 640x360, 24 ms typical delay from the app to the computer, about 40 minutes of live video on one charge (estimate from a 2-minute run).
