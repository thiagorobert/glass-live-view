# Glass live view

An Android app that streams a Google Glass's camera and microphone to one computer on your own network. No root, no libraries,
no cloud.

## Why

A Google Glass had been lying in a drawer. Google stopped supporting it years ago, but the camera and the microphone still sit in the
best place to ask an AI assistant about something in front of you: "what does this say?", "why doesn't the printer print?".
For that the picture and the sound have to get to a computer, quickly, and only when the wearer wants it.

## How it was useful

- Hold the camera button, look at something, ask. A program on the computer hands the pictures and the words to the assistant.
  That program is not part of this repo; anything that can read MJPEG and WAV over HTTP will do.
- 640x360 at 15 frames a second, typically 24 ms from the app to the computer. Starting from a dark display, the first picture is
  there about 2 seconds after the hold.
- It also took down the room names during a walk through the house to measure the Wi-Fi
  ([wifi-walk](https://github.com/thiagorobert/wifi-walk)).

## It shows when it captures

- Nothing is captured until a client asks. The camera is open only while a video or photo client is connected, the microphone
  only while a sound client is.
- The display then says "LIVE: camera" or "LIVE: microphone" in large red letters. If that can't be shown, the capture is refused.
- Only the addresses you list can connect. No background service, and no picture or sound is kept on the Glass.
- It stops by itself after 5 minutes, when it gets hot, or when the battery is low.

People around you can't read the display. Tell them.

## What you need

- A Google Glass Explorer Edition with USB debugging on. Tried on Android 4.0.4 (XRR10) and 4.4.4 (XE24).
- A computer with `adb`, and to build it: Linux, a JDK that still compiles for Java 7 (tested with 11; 20 and newer can't), `zip`, `unzip` and three pieces of Google's SDK (about 100 MB).

## Start

    git clone https://github.com/thiagorobert/glass-live-view && cd glass-live-view
    mkdir sdk && cd sdk
    curl -LO https://dl.google.com/android/repository/android-15_r05.zip
    curl -LO https://dl.google.com/android/repository/build-tools_r30.0.3-linux.zip
    unzip -q android-15_r05.zip && unzip -q build-tools_r30.0.3-linux.zip
    cp android-4.0.4/android.jar . && mv android-11 build-tools && cp build-tools/lib/d8.jar .
    cd .. && ./build.sh                         # makes work/out/glasscam.apk and, once, a signing key: keep it

    adb install -r work/out/glasscam.apk
    adb shell am start -n local.glasscam/.MainActivity --es allow 192.168.1.10      # your computer's address
    ffplay -fflags nobuffer http://GLASS:8090/video.mjpeg                           # GLASS = the Glass's address

Photos, sound, starting with the camera button, all options, saving battery, and what was measured: [docs/details.md](docs/details.md).

## What it can't do

- Protect the stream: it is plain HTTP, and the only lock is the list of addresses. Use it on a network you trust.
- Run for long: about 40 minutes of live video on one charge (estimated from a 2-minute run).
- Work with the newer Glass Enterprise Editions: not tried.

Written with Claude (Anthropic's AI), which did most of the typing. Google Glass is a Google product; this project is not
affiliated with Google. MIT license, see [LICENSE](LICENSE).
