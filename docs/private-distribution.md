# Private distribution

Kestrel is distributed **privately**. Only you and the people you explicitly
add can see the source or download the APK. There is no public listing, no
discoverability, and nothing to stumble onto.

## How access works

GitHub ties release downloads to repository access. Because the APK is attached
to a release **inside `Kestrel-2.0`**, exactly one rule decides who can get it:

> If they can read the repository, they can download the APK. If they can't,
> the release, the assets and the source all return `404`.

So there is nothing extra to configure for the "others I allow" part — adding
someone as a collaborator grants them the code and the APK together.

## Adding someone

Settings → **Collaborators and teams** → *Add people*:

`https://github.com/DarkStorm909/Kestrel-2.0/settings/access`

Pick the role by what you want them to do:

| Role | They can | Use for |
| --- | --- | --- |
| **Read** | View code, download the APK, open issues | Friends and testers who just want to run it |
| **Triage** | Read + manage issues | Someone helping you track bugs |
| **Write** | Push commits, merge PRs | Co-maintainers |
| **Admin** | Change settings, manage access | Nobody but you, normally |

**Read** is the right choice for everyone who only wants to install the app.

GitHub will email them an invitation, or send them the invite link from that
same page. Invitations **expire after 7 days** — resend if they miss it.

## Removing someone

Same page → the person's row → *Remove*. Their session token dies immediately;
they lose the repo and the APK on the next page load. The APK already on their
phone keeps working (it's a local install) — this controls future downloads,
not devices. If a specific build must stop working, that requires a signing-key
rotation, not an access change.

## What is private, and what is not

| Thing | State | Note |
| --- | --- | --- |
| `Kestrel-2.0` source | **Private** | Anonymous request → `404` |
| `latest-android` APK release | **Private** | Lives in this repo, inherits its access |
| `v2.0.0` desktop release | **Private** | Notes only, no binaries |
| `Kestrel-Releases` | **PUBLIC — action needed** | Still hosts a signed APK, readable by anyone |

### The one thing left to close

`Kestrel-Releases` was created earlier as a public download host and still
serves `Kestrel-Android.apk` to anyone with the URL, no account required. Since
nothing points at it any more, close it:

1. Open `https://github.com/DarkStorm909/Kestrel-Releases/settings`
2. Scroll to **Danger Zone** → *Change repository visibility* → **Change to
   private**
3. Confirm by typing the repository name

Or delete it entirely — it holds a single release and one placeholder README:

`Settings → Danger Zone → Delete this repository`

After either change, verify from a private browser window: the old URL should
return `404`. The APK for you and your invitees keeps working from
`https://github.com/DarkStorm909/Kestrel-2.0/releases/tag/latest-android`.

> Do this **before** inviting anyone outside your trust circle — that public
> APK was signed with the keystore that is still committed to the repo.

## Things to keep in mind

- **Private does not mean encrypted.** GitHub and anyone with repo access can
  read everything, including commit history. Do not commit secrets.
- **The committed keystore is still in history.** `android/app/kestrel-release-key.p12`
  and its password are readable by anyone you invite with Read access. Rotate it
  (see `android/SIGNING.md`) before widening the circle.
- **Issues are visible to collaborators.** If a tester pastes a URL or a log with
  something private in it, that is visible to everyone in the repo.
- **Don't post screenshots with the repo URL visible** if you want to keep it
  unlisted. A private repo's path still reveals its name.

## If you later change your mind

Making the repo public is a one-click change, and every existing release,
APK and download link starts working for anonymous users immediately. There is
no separate switch for releases — repository visibility is the switch.
