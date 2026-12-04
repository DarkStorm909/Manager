# Distribution model

**Source is private. The APK is public.**

| | Repo | Visibility | Purpose |
| --- | --- | --- | --- |
| Source | [`Kestrel-2.0`](https://github.com/DarkStorm909/Kestrel-2.0) | **Private** | Code, issues, releases notes. Only you and invited people. |
| Downloads | [`Kestrel-Releases`](https://github.com/DarkStorm909/Kestrel-Releases) | **Public** | The signed APK. Anyone can install it. |

That split is deliberate: people who want the *app* should never need access to
the *source*. A public download repo means no invitations, no expiry, no
friction — while the code stays yours.

## How it fits together

```
private:  Kestrel-2.0  ──CI──►  public: Kestrel-Releases
   │                                    │
   │                                    ├── latest-android  (APK, canonical)
   │                                    └── used by the in-app updater
   └── developers / collaborators only
```

Three things depend on the public repo, and all three are now wired to it:

1. **README / ANDROID.md** link to `Kestrel-Releases/releases/latest`.
2. **CI** publishes every `main` build into `Kestrel-Releases` under the
   `latest-android` tag.
3. **The Android in-app updater** calls
   `api.github.com/repos/DarkStorm909/Kestrel-Releases/releases/latest`.

That third one was broken before this change: it pointed at
`DarkStorm909/Kestrel`, the repo that has since been made private, so every
update check silently failed and no user ever saw an update prompt.

## One-time setup: the publish token

`GITHUB_TOKEN` can only write to the repo the workflow runs in. Publishing to a
different repository needs a token of its own.

1. Create a **classic** personal access token with `repo` scope:
   `https://github.com/settings/tokens/new?scopes=repo&description=Kestrel+Releases+publisher`
2. In `Kestrel-2.0` → Settings → Secrets and variables → Actions → *New
   repository secret*:

   | Name | Value |
   | --- | --- |
   | `RELEASES_TOKEN` | the token from step 1 |

Until this secret exists, the "Publish APK to Kestrel-Releases" step fails
loudly rather than silently skipping — that is intentional.

## Keeping the public repo tidy

`Kestrel-Releases` currently has one release tagged **`Kestrel`**, published
before the pipeline was rewired. CI now writes to **`latest-android`**, so delete
the old one to avoid two competing "latest" releases:

`https://github.com/DarkStorm909/Kestrel-Releases/releases` → the `Kestrel`
release → *Delete* (also delete the tag).

After that, `releases/latest` resolves unambiguously to the APK CI produces.

## Who can see what

| Person | Can read source | Can download APK |
| --- | --- | --- |
| Anyone on the internet | No — `404` | **Yes** |
| People you invite (Read role) | Yes | Yes |
| You | Yes | Yes |

Adding someone to the private repo is therefore only for people who need the
**code** — testers and normal users just download the APK.

## Adding a collaborator

Settings → Collaborators and teams →
`https://github.com/DarkStorm909/Kestrel-2.0/settings/access`

| Role | Grants | Use for |
| --- | --- | --- |
| **Read** | View code, open issues | Someone reviewing or testing against source |
| **Triage** | Read + manage issues | Issue wranglers |
| **Write** | Push, merge | Co-maintainers |
| **Admin** | Settings and access | Only you |

Invitations expire after **7 days**; resend if missed. Removing someone ends
their source access immediately — the APK already on their phone keeps working,
because it is a local install.

## Security notes

- **The public APK is signed with the committed keystore.** Because the APK is
  now downloadable by anyone, the still-committed
  `android/app/kestrel-release-key.p12` plus its password in
  `build.gradle.kts` is the highest-risk item in the project — anyone can build
  a malicious "Kestrel update" that Android accepts. Rotate it: see
  [`android/SIGNING.md`](../android/SIGNING.md).
- **Only the APK is public.** No source, no commit history, no keystore is
  exposed through `Kestrel-Releases` — it contains one release and one asset.
- **Keep build notes out of the public release body** if they mention anything
  internal. The CI-generated notes are written to be safe to publish.
- **Actions logs on a private repo are private**, so CI output is not exposed.
