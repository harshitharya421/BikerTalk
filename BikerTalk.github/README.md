# BikerTalk: rider ↔ pillion Bluetooth intercom (Android)

Two phones talk directly to each other over Bluetooth Classic (RFCOMM).
No internet, no SIM, no mobile network, no Wi-Fi.

## How it works

```
Rider earbud ⇄ Rider phone ⇄ (Bluetooth link) ⇄ Pillion phone ⇄ Pillion earbud
```

- Each phone records its wearer's voice (earbud mic if connected, otherwise phone mic),
  with Android noise suppression / echo cancel / auto-gain turned on.
- Voice is compressed with µ-law (16 kHz, about 128 kbit/s) and streamed over the Bluetooth socket.
- The other phone decodes it and plays it into its own earbud with an adjustable volume boost.
- Full duplex: both can talk at the same time.
- "Send only when I speak" (VOX) stops wind noise being sent while you are silent.
- Runs as a foreground service, so it keeps working with the screen off and the phone in a pocket.
- Auto-reconnects if the link drops.

## Build

1. Install Android Studio (Koala or newer).
2. File → Open → select this `BikerTalk` folder, wait for Gradle sync.
3. Connect your Android phone (USB debugging on), press Run.
   Repeat for the second phone, or use Build → Build APK(s) and install the APK on both.

Needs Android 8.0 (API 26) or higher on both phones.

## Use

1. Pair the two phones once: Settings → Bluetooth.
2. Connect each person's earbud or helmet headset to their own phone.
3. Rider opens the app → **RIDER: Start and wait for pillion**.
4. Pillion opens the app → selects the rider's phone in the list → **PILLION: Connect**.
5. Status turns green: "Connected". Put phones in pockets and ride.

## Notes

- Start the earbuds first, then the app, so audio routes to the earbud.
- Some earbuds only expose their mic during calls (Bluetooth SCO). The app asks Android for that
  route; if the earbud refuses, the phone mic and speaker are used instead.
- Bluetooth range is about 10 m: fine for two people on one bike.

## Files

- `IntercomService.kt`: Bluetooth link, audio capture/playback, routing, reconnect
- `MainActivity.kt`: UI, permissions, paired-device list
- `MuLaw.kt`: audio compression
