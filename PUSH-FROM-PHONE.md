# Getting Kestrel onto GitHub from your phone

You have no files on your phone and don't want to do a lot of downloading. This
page is about the shortest route that actually works.

## First, the honest part

**One download is unavoidable.** Kestrel's files live on Arena's servers, not on
your phone. Something has to carry ~150 KB of text to your phone, and a download
is that something. There is no way for me to write directly into your GitHub
account — Arena offers no GitHub integration I can reach, in this chat or any
other.

What I *can* do is make it **one download and two commands**, instead of
seventeen files and a lot of copying. That's this page.

> **Note on your GitHub app:** it being connected in your phone's browser doesn't
> help me here — I run on Arena's servers with no access to your phone's logged-in
> sessions. And to be clear, the GitHub connector isn't available to me at all;
> a new chat won't change that. So the push happens from your side, guided.

---

## Route A — GitHub's website only (no Termux, no commands)

Best if you want zero terminal setup. You'll add files through the browser.

**1. Download the archive.**
In this workspace, download `kestrel.zip`. Save it to your phone.

**2. Create the repo.**
In the GitHub app or mobile site: **+** → **New repository** → name it `kestrel`.
Tick **Private** if you want. **Leave "Add a README", ".gitignore" and "license"
unticked** — the repo must start completely empty. Create it.

**3. Unzip and upload.**
Open your phone's file manager (Files by Google, or similar), unzip
`kestrel.zip`. You'll get a `kestrel` folder containing subfolders `kestrel/`,
`tests/`, `docs/`.

In the GitHub app, open your new repo → **Add file** → **Upload files** →
choose the **contents** of the unzipped folder. On Android you can select the
whole folder from the file picker; on iOS, upload folder by folder
(`kestrel/`, `tests/`, `docs/`, then the loose files).

Type a commit message and commit. Done.

**What you lose:** the commit *history* and the `v1.0.0` / `v1.1.0` tags — the
files all land in one commit. If history matters, use Route B.

> Uploading 17 files through a mobile browser is genuinely tedious. Route B is
> less work despite having commands.

---

## Route B — Termux, two commands (recommended)

Termux is a real terminal for Android. This route is faster than tapping through
uploads, and it keeps the history and tags.

### 1. Install Termux

From **F-Droid** — <https://f-droid.org/packages/com.termux/>. Not the Play Store
build; that one is abandoned and its Python is broken.

### 2. Set it up

Open Termux and paste these three lines (tap and hold to paste):

```bash
pkg update -y && pkg install -y git unzip
termux-setup-storage
```

Tap **Allow** when Android asks about storage.

### 3. Move the zip in

Download `kestrel.zip` from this workspace to your phone (it lands in
`Download/`), then in Termux:

```bash
cd ~
unzip /storage/emulated/0/Download/kestrel.zip
cd kestrel
```

### 4. Create an empty repo on GitHub

In the GitHub app: **+** → **New repository** → name `kestrel`. **Leave all
"initialize" checkboxes unticked.** Create it.

### 5. Make a token

GitHub does not accept account passwords for `git push`. On your phone open
<https://github.com/settings/tokens> → **Generate new token (classic)** → tick
the **`repo`** box → **Generate** → copy it. Keep it somewhere safe for a minute.

### 6. Push

```bash
./push-from-phone.sh https://github.com/YOURNAME/kestrel.git
```

It asks for a username and password: **username** is your GitHub name,
**password** is the **token** you just copied (it won't show while you type —
that's normal).

When it finishes:

```
Done. Open https://github.com/YOURNAME/kestrel.git in your browser.
```

Your repo now has all four commits and both tags.

### If something goes wrong

The script turns the three common failures into instructions:

| It says | Meaning |
| --- | --- |
| *GitHub rejected the login* | You typed your password. Use the **token** instead. |
| *The remote already has commits* | You let GitHub create a README. Either make a new empty repo, or run the `--force` line it prints. |
| *GitHub says that repo does not exist* | Wrong URL, repo not created yet, or a private repo with a token missing the `repo` scope. |

---

## Route C — the `gh` CLI (cleanest, if you like terminals)

This skips the "create the repo on the website" step and handles auth for you:

```bash
pkg install -y gh git unzip
cd ~ && unzip /storage/emulated/0/Download/kestrel.zip && cd kestrel

gh auth login                     # choose GitHub.com → HTTPS → login with a browser
gh repo create kestrel --private --source=. --push
```

That creates the repo **and** pushes in one command. Then push the tags:

```bash
git push origin --tags
```

---

## Do you actually need GitHub?

Worth asking, since the goal is running Kestrel, not owning a repo.

- **To run it on your phone:** you don't. Unzip it, `cd kestrel`, `./run.sh`. See
  **ANDROID.md**. GitHub adds nothing.
- **To run it on a computer later:** you don't either — copy the zip over.
- **GitHub earns its keep** when you want to: keep a backup in the cloud, edit on
  one device and pull on another, share it, or have a place to report issues.

If none of those matter right now, skip the repo and just run it.

---

## Once it's up

```bash
# On a computer
git clone https://github.com/YOURNAME/kestrel.git
cd kestrel && ./run.sh

# On the same phone, later
cd ~/kestrel && git pull
```

Two things to keep in mind:

- **Never commit `.env`.** It's already in `.gitignore` — keep it that way; that's
  where secrets would go.
- **A token is a password.** If you pasted it somewhere public or shared a
  screenshot, revoke it at <https://github.com/settings/tokens> and make a new one.
