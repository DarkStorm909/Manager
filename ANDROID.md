# Kestrel on Android

Kestrel now ships with **three ways** to use it as an Android app — including a **native Android APK** (`android/`) built automatically on GitHub Actions with Android **Share Sheet** support (share links directly from YouTube, TikTok, Instagram, X, or Chrome into Kestrel).

| Option | App Experience | Download Engine Runs On… | Best For |
| --- | --- | --- | --- |
| **1. Native Android APK (`android/`)** | Real installed Android APK + Share Sheet + `magnet:` handler | Your phone (Termux) **or** your PC over Wi-Fi | Best native feel; one-tap sharing from YouTube / social apps |
| **2. Installable PWA (Chrome)** | Home-screen web app + Share Target | Your PC over Wi-Fi or local Termux | Zero APK install |
| **3. Standalone On-Device Engine (Termux)** | Runs `yt-dlp` + `aria2` + `ffmpeg` directly on Android | The phone itself | Downloading up to 4K/8K when your PC is off |

> **Tip:** Combining **Option 1 (Native APK)** + **Option 3 (Termux)** gives you a 100% standalone Android app with native Share Sheet integration and full `yt-dlp` + `aria2` + `ffmpeg` power right on your phone.

---

## 1. Native Android App (APK)

The repository includes a native Kotlin Android project in [`android/`](android/) and an automated GitHub Actions workflow (`.github/workflows/android.yml`) that compiles an installable `Kestrel-Android.apk` on every update.

### Features of the Native APK
- **Android Share Sheet integration:** Tap **Share → Kestrel** inside YouTube, TikTok, Instagram, X/Twitter, Reddit, or any browser to queue the video immediately.
- **Magnet link handler:** Tapping any `magnet:?` link on Android offers Kestrel directly.
- **Dual-mode connection:** Works with an on-device Termux Kestrel server (`http://127.0.0.1:8777`) **or** a computer running `./mobile.sh` on your Wi-Fi (`http://192.168.x.x:8777`). Tap the **Server** pill in the bottom-right corner anytime to switch.
- **Native Downloads integration:** Saving any finished file from the **Files** tab downloads it into Android's `Downloads/Kestrel` folder via Android's `DownloadManager`.

### How to Download & Install the APK from GitHub
1. Open your repository's [**Releases**](../../releases) page on GitHub (or directly open the **Kestrel for Android (Latest APK)** release) and tap **`Kestrel-Android.apk`** under **Assets** to download it directly to your phone. *(Alternatively, grab the `Kestrel-Android-APK` artifact from the **Actions** tab.)*
2. Open `Kestrel-Android.apk` on your Android phone and tap **Install** (allow "Install unknown apps" if prompted).
3. Launch **Kestrel**:
   - If running the engine **on your phone via Termux** (Section 3 below), leave the server set to `http://127.0.0.1:8777`.
   - If running the engine **on your computer**, run `./mobile.sh` on your PC and enter the printed `http://192.168.x.x:8777` address.

### Building the APK Locally (Optional)
If you have Android Studio or JDK 17 + Android SDK installed:
```bash
cd android
gradle assembleRelease
# Output: android/app/build/outputs/apk/release/app-release.apk
```

---

## 2. Installable Web App (PWA — No APK Needed)

### On your computer
```bash
cd kestrel
./mobile.sh
```
`mobile.sh` sets `KESTREL_ALLOW_REMOTE=1` and prints your LAN URL:
```
open on your phone → http://192.168.1.42:8777
```

### On your phone
1. Connect your phone to the **same Wi-Fi** as your computer.
2. Open **Chrome** and visit the printed `http://192.168.x.x:8777` URL (or `http://127.0.0.1:8777` if running Termux on-device).
3. Tap **⋮** → **Add to Home screen** / **Install app**.

---

## 3. Running the Download Engine On-Device (Termux)

Because `yt-dlp`, `aria2c`, and `ffmpeg` run natively in Termux, your phone can download and merge 4K/8K videos, audio-only MP3s, parallel direct files, and torrents with **no computer required**. Finished files land directly in `/storage/emulated/0/Download/Kestrel` where Android's Files and Gallery apps can see them.

### 1. Install Termux
Install **Termux** from **F-Droid** (<https://f-droid.org/packages/com.termux/>) or GitHub Releases (do **not** use the outdated Play Store build).

### 2. Grant Storage Access
```bash
termux-setup-storage
```
Tap **Allow** when Android prompts you.

### 3. Clone & Set Up Kestrel
```bash
pkg update -y && pkg install -y git
git clone https://github.com/DarkStorm909/Kestrel.git ~/kestrel
cd ~/kestrel
./mobile-setup.sh
```

### 4. Start the Engine
```bash
./run.sh
```
Now open the **Kestrel Android App** (connected to `http://127.0.0.1:8777`) or visit `http://127.0.0.1:8777` in your browser!

### Tips for Smooth Background Downloads on Android
- **Prevent Android from sleeping mid-download:** Expand the Termux notification and tap **Acquire wakelock**.
- **One-tap home-screen start:** Install **Termux:Widget** from F-Droid, create `~/.shortcuts/Start Kestrel` containing:
  ```bash
  #!/data/data/com.termux/files/usr/bin/bash
  termux-wake-lock
  cd ~/kestrel && exec ./run.sh
  ```
  and `chmod +x ~/.shortcuts/"Start Kestrel"`.
