# Pushing Kestrel to GitHub from a Phone

If you have a copy of Kestrel on an Android phone (for example, inside Termux or a ZIP archive) and want to push it to your own GitHub repository, pick one of the three routes below.

---

## Route A — Termux + `push-from-phone.sh` (recommended)

Termux gives you a real terminal on Android and preserves commit history and tags.

### 1. Install Termux

Install Termux from **F-Droid** (<https://f-droid.org/packages/com.termux/>) or GitHub Releases. Avoid the Play Store build, which is unmaintained.

### 2. Install `git`

```bash
pkg update -y && pkg install -y git unzip
```

### 3. Create an empty repository on GitHub

In the GitHub mobile app or website: **+** → **New repository** → name it `kestrel`.
Leave **"Add a README"**, **".gitignore"**, and **"license"** unticked so the repository starts empty.

### 4. Create a personal access token

GitHub requires a token instead of an account password for HTTPS `git push`:

1. Open <https://github.com/settings/tokens>
2. Choose **Generate new token (classic)** → tick the **`repo`** scope → **Generate**
3. Copy the token

### 5. Push

From inside your `kestrel` directory:

```bash
./push-from-phone.sh https://github.com/YOURNAME/kestrel.git
```

When prompted, enter your GitHub username and paste the **token** as the password.

| Message | Meaning |
| --- | --- |
| *GitHub rejected the login* | You entered your account password instead of a personal access token. |
| *The remote already has commits* | The repo was initialized with a README. Create an empty repo or run `git push --force -u origin main`. |
| *GitHub says that repo does not exist* | Check the URL, ensure the repo exists, and verify the token has the `repo` scope. |

---

## Route B — GitHub CLI (`gh`)

If you prefer browser-based authentication instead of creating a token manually:

```bash
pkg install -y gh git
cd kestrel
gh auth login                     # GitHub.com → HTTPS → Login with a web browser
gh repo create kestrel --private --source=. --push
git push origin --tags
```

---

## Route C — GitHub web upload (no terminal)

1. Create an empty repository on GitHub (all initialization checkboxes unticked).
2. Extract your Kestrel archive in your phone's file manager.
3. Open the new repo → **Add file** → **Upload files**, select the contents of the `kestrel` folder, and commit.

---

## Security reminders

- **Never commit `.env`.** `.env` is ignored via `.gitignore` so local settings and paths stay off GitHub.
- **Treat tokens like passwords.** If a token is exposed, revoke it immediately at <https://github.com/settings/tokens>.
