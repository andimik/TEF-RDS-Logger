# TEF RDS Logger

Android Compose app for capturing and decoding RDS Spy frames from TEF6686_ESP32 Wi‑Fi receivers (TCP 7373), saving `.spy` logs, and generating matching RDS Spy-style `.txt` reports.

Based on some initial code and idea from Andreas Mikula. 

## Requirements
- JDK 21 (Gradle wrapper managed)
- Android SDK platform **36.1** and build-tools **36.1.0**
- minSdk 28, target/compileSdk 36

## Build
```bash
./gradlew --version          # primes wrapper
./gradlew :app:assembleDebug # produces app/build/outputs/apk/debug/app-debug.apk
```

## Releases
Each successful build on `main` is published as a GitHub Release. Download the versioned release APK from the repository's [Releases](https://github.com/andimik/TEF-RDS-Logger/releases) page; release tags include the app version and Actions build number.

## Usage
1) Launch the app on the same Wi-Fi network as the TEF6686_ESP32 receiver. The app listens for five seconds for TEF logbook broadcasts on UDP port 9100 and fills in the receiver IP when it discovers one. If multiple receivers broadcast, choose one from the popup.
2) Tap **Start** to begin capturing over TCP port 7373. If discovery does not find the receiver, enter its IP manually before tapping **Start**.
3) Switch to **Capture** to view incoming hex blocks and **Decode** for parsed services.  
4) Stop capture, then tap **Save**, enter the log's user name, town, optional notes, and frequency in MHz, and confirm to write a timestamped `.spy` log and matching `.txt` RDS Spy-style report in `Download/TEF RDS Logger`. The report summarizes the decoded program, radiotext and RT+ tags (including raw tag fields), frequencies, EON, and group proportions with decimal group labels. It also compares decoded RDS clock time with the device clock when CT data is available; a positive time error means the broadcast clock is ahead, and a negative error means it is behind. CT has one-minute resolution, so the reported time error can vary by up to about one minute even when both clocks agree. Errors over 60 seconds are formatted with calendar years, months, days, and smaller units as needed. BER is reported as unavailable because the receiver stream does not provide it. These metadata fields are prefilled from the previous save and can be changed for each file. Tap **Open logs folder** to open that folder in the file manager, or **Load .spy files** to choose a `.spy` file from the app's logs folder.
5) Loaded logs decode in the app at **1x speed** by default. Use **Pause/Play** and the four-stage slider to choose **0.5x**, **1x**, **2x**, or **Load all** (decode the complete file without waiting). 1x matches live speed (**1,187.5 bit/s**, about 88 ms per 104-bit group).

## Logging behavior
- The decoder processes every received frame, while the capture log omits consecutive identical frames to avoid duplicate rows.
- The UI shows the latest 1,000 logged lines for readability.
- Capture shows a CRC block-error rate from `----` blocks in received RDS Spy groups. This is not a bit error rate (BER); the RDS Spy protocol does not provide bit-level quality data.
- Saving writes the full session to a `.spy` file (no truncation) in the shared `Download/TEF RDS Logger` folder on Android 10 and newer, with a timestamped name like `<pi-or-rds>_YYYYMMDD_HHmmss.spy`. Older Android versions keep logs in the app-specific Downloads directory.
- Each saved file begins with a recorder metadata line containing the app version, save date/time, source number, user name, town, notes, and frequency. These metadata values are stored in the app's private preferences.
- Clearing or starting a new session resets the in-memory log and decode state.
