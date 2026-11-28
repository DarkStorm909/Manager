#!/usr/bin/env bash
# Push Kestrel to GitHub from a phone (Termux) or any terminal.
#
#   ./push-from-phone.sh https://github.com/YOU/kestrel.git
#
# If this folder still has no git history (for example you copied the files out
# of the zip instead of extracting the whole thing), it initialises one first.
set -euo pipefail
cd "$(dirname "$0")"

say()  { printf '\033[36m%s\033[0m\n' "$*"; }
warn() { printf '\033[33m%s\033[0m\n' "$*"; }
die()  { printf '\033[31m%s\033[0m\n' "$*" >&2; exit 1; }

command -v git >/dev/null 2>&1 || die "git is not installed.
  Termux:        pkg install git
  Debian/Ubuntu: sudo apt install git"

REPO="${1:-}"
if [ -z "$REPO" ]; then
  printf 'Your repo URL (https://github.com/USER/kestrel.git): '
  read -r REPO
fi
[ -n "$REPO" ] || die "No repo URL given."

case "$REPO" in
  *://*|git@*|*/*) ;;   # https, ssh, file:// and local paths all pass
  *) die "That doesn't look like a git URL. It should look like
   https://github.com/yourname/kestrel.git" ;;
esac

# --- history -------------------------------------------------------------
if [ ! -d .git ]; then
  warn "No .git folder here — creating a fresh repository."
  git init -q
  git config user.name  "${GIT_AUTHOR_NAME:-$(git config --global user.name || echo Kestrel)}"
  git config user.email "${GIT_AUTHOR_EMAIL:-$(git config --global user.email || echo you@example.com)}"
  git add -A
  git commit -q -m "Kestrel — a fast, universal downloader"
fi

# GitHub's default branch is "main"; a fresh git init may say "master".
BRANCH="${KESTREL_BRANCH:-main}"
if ! git rev-parse --verify --quiet "refs/heads/$BRANCH" >/dev/null; then
  # Rename whatever the current branch is. Must happen before touching HEAD:
  # pointing HEAD at a not-yet-existing branch makes the rename fail.
  git branch -M "$BRANCH" 2>/dev/null || true
fi
git symbolic-ref HEAD "refs/heads/$BRANCH" 2>/dev/null || true
git rev-parse --verify --quiet "refs/heads/$BRANCH" >/dev/null || {
  die "Could not find or create a '$BRANCH' branch. Run 'git log --oneline' to
see what this repo contains, or set KESTREL_BRANCH=master if it uses that name."
}

# --- remote --------------------------------------------------------------
if git remote get-url origin >/dev/null 2>&1; then
  EXISTING="$(git remote get-url origin)"
  if [ "$EXISTING" != "$REPO" ]; then
    say "Pointing origin from $EXISTING to $REPO"
    git remote set-url origin "$REPO"
  fi
else
  git remote add origin "$REPO"
  say "Added origin → $REPO"
fi

# --- push ----------------------------------------------------------------
ERR_FILE="$(mktemp "${TMPDIR:-/tmp}/kestrel-push.XXXXXX")"
trap 'rm -f "$ERR_FILE"' EXIT
say "Pushing '$BRANCH' and tags to $REPO …"
if git push -u origin "$BRANCH" 2>"$ERR_FILE"; then
  git push origin --tags 2>/dev/null || warn "Branch pushed; tags were rejected (already present?)."
  say "Done. Open $REPO in your browser."
  exit 0
fi

ERR="$(cat "$ERR_FILE" || true)"

case "$ERR" in
  *"Authentication failed"*|*"could not read Username"*|*"Password authentication"*|*"Invalid username or password"*)
    cat >&2 <<'MSG'

GitHub rejected the login. Passwords do not work for git — it needs a token:

  1. Open https://github.com/settings/tokens on your phone
  2. Generate new token (classic) → tick the "repo" scope → Generate
  3. Copy the token, then run this again and paste it as the PASSWORD
     (username is your GitHub username; the token is the password)

Or skip tokens entirely with the GitHub CLI:
  pkg install gh && gh auth login && gh repo create kestrel --private --source=. --push
MSG
    ;;
  *"rejected"*|*"non-fast-forward"*|*"fetch first"*)
    cat >&2 <<'MSG'

The remote already has commits (probably a README created with the repo).
Either delete that repo and make a truly empty one, or overwrite it with:

  git push --force -u origin main

That replaces the remote's history with this folder's — fine for a brand-new repo.
MSG
    ;;
  *"not found"*|*"does not exist"*|*"Repository not found"*)
    cat >&2 <<'MSG'

GitHub says that repo does not exist. Check that:
  - the URL is correct (https://github.com/YOURNAME/kestrel.git)
  - you created the repo first, and it is empty
  - if it is private, your token has the "repo" scope
MSG
    ;;
  *)
    printf '%s\n' "$ERR" >&2
    ;;
esac
exit 1
