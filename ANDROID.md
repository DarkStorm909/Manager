# Kestrel on Android

Kestrel is a Python app, so Android needs a Python runtime. There are two ways to
get it on your phone — pick based on whether you want downloads to run **on the
phone** or **on your computer**.

| | Download engine runs on… | Best for |
| --- | --- | --- |
| **A. Installable web app** | your computer | Most people. Nothing to install on the phone. |
| **B. Termux (on-device)** | the phone itself | Downloads while the computer is off. |

Either way you end up with a Kestrel icon on your home screen.

---

## A. Installable web app (recommended)

### On your computer

```bash
cd kestrel
./mobile.sh
```

`mobile.sh` sets `KESTREL_ALLOW_REMOTE=1` so the phone can reach it, then prints
something like:

```
open on your phone → http://192.168.1.42:8777
open on this machine → http://127.0.0.1:8777
```

Keep that terminal open.

### On your phone

1. Connect the phone to the **same Wi-Fi** as the computer.
2. Open **Chrome** and type the `open on your phone` address exactly, including
   `http://` — Chrome will otherwise search for it.
3. Tap the **⋮** menu (top right) → **Add to Home screen** → **Install**.
4. Launch it from your home screen. It opens full screen with no browser bars,
   its own icon, and works like a native app.

> **If the page doesn't load:** your computer's firewall is probably blocking
> port 8777. Allow it, and make sure both devices are on the same network (not
> one on Wi-Fi and the other on mobile data, and not on a "guest" network that
> isolates devices).

> **No "Install" option?** Chrome only offers installation on `https` or
> `localhost`. On a plain `http://192.168.x.x` address it will offer
> **"Add to Home screen"** instead, which still gives you a home-screen icon and
> a chrome-free window — just not the full install path. Everything still works.

### Good to know

- Downloads are saved **on your computer**, in `~/Downloads/Kestrel`. Use the
  **Files** tab to preview or play them on the phone.
- Signing in to YouTube-style sites isn't possible for the phone's browser
  session — cookies live on the computer. For stubborn videos, use option B or
  pass cookies as described in the README.
- Don't use this on public Wi-Fi. There is **no authentication** — anyone on the
  network who finds the port can queue downloads. `mobile.sh` warns you about
  this on startup. Stop it with `Ctrl`+`C` when you're finished.

---

## B. On-device with Termux

Fully standalone: aria2 and ffmpeg run on the phone, downloads land in
`/storage/emulated/0/Download/Kestrel`, and you can close the computer.

### 1. Install Termux

Get it from **F-Droid** (<https://f-droid.org/packages/com.termux/>) or GitHub
releases. **Do not** use the Play Store build — it is abandoned and its Python is
broken.

### 2. Give Termux access to storage

```bash
termux-setup-storage
```

Tap **Allow** on the Android prompt. Without this, downloads can't be saved
anywhere you can find them.

### 3. Install the dependencies

```bash
pkg update -y
pkg install -y python aria2 ffmpeg git
```

That's ~200 MB and takes a few minutes. (The repo also ships `mobile-setup.sh`,
which runs exactly these commands.)

### 4. Get Kestrel onto the phone

Either unzip `kestrel.zip` into Termux's home, or:

```bash
git clone https://github.com/YOURNAME/kestrel.git
cd kestrel
```

### 5. Run it

```bash
./run.sh
```

Then open `http://127.0.0.1:8777` **in your phone's browser** — no `mobile.sh`
needed, since the phone is talking to itself.

### 6. Keep it running comfortably

- **Stop Android from killing it:** open Termux's notification and tap
  **Acquire wakelock**.
- **Start it in one tap:** `pkg install termux-api widget` and add a Termux
  widget with the command `cd ~/kestrel && ./run.sh`. Or `pkg install termux-services`
  to run it at boot.
- **If pip fails to build something**, install the compilers once:
  `pkg install -y rust binutils libjpeg-turbo` — rare, but a wheel can be missing
  for your CPU.

### Termux limits worth knowing

- **BitTorrent is slower on mobile data** — peers are harder to reach behind
  carrier NAT. Wi-Fi is much better.
- **Batch downloads stop when the screen sleeps** unless the wakelock is held.
- **Battery:** parallel connections keep the CPU and radio busy. Lower the
  connections with `KESTREL_SPLIT=2 ./run.sh` on a metered connection.

---

## Which should you use?

Use **A** if your computer is usually on — it's faster, keeps the queue in one
place, and needs zero phone setup. Use **B** if you want downloads that survive
your computer being off, or you're away from home.

You can run both. They keep separate queues; only the download folder is shared
if you point them at the same place.
