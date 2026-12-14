# Publishing SillyPad on Google Play

Everything here is done by you, in your own Google accounts. Steps 1–3 are one-time setup.
Text and graphics to paste in are in `store/listing.md`, `store/icon-512.png` and `store/feature-graphic.png`.

---

## 1. Google Play developer account (one time)
1. Go to https://play.google.com/console/signup and create a **personal** account.
   It costs a one-time US$25, and Google verifies your identity (ID, and sometimes a phone check).
2. **New personal accounts must run a closed test first:** at least **12 testers**, opted in for **14 days in a row**,
   before you can publish to everyone (step 9). Start recruiting friends now. Aim for 15 or more, in case someone drops out.

## 2. Public downloads, private code (one time)
The code stays private in **SillyCrap/SillyPad**. Downloads and the privacy policy are published to the public repo
**SillyCrap/SillyPad-downloads**, which the app's **Set up your PC** screen and the Bridge's update check use.
1. Create the public repo **SillyCrap/SillyPad-downloads** (it may be empty).
2. Make a fine-grained token (GitHub → Settings → Developer settings → Fine-grained tokens) with access to
   **only SillyPad-downloads** and **Contents: Read and write**. Add it to **SillyCrap/SillyPad → Settings → Secrets and
   variables → Actions** as `DOWNLOADS_TOKEN`.
3. Publish a release on SillyPad with a tag such as `v2.1.1`. The Build workflow attaches `SillyPad.apk`,
   `SillyPadBridge.exe` and `SillyPadBridge-SteamDeck.tar.gz`, then copies them (with the same title and notes, a README
   and the privacy policy) to SillyPad-downloads. For a release made before this was set up:
   **Actions → Publish downloads (SillyPad-downloads) → Run workflow**.
4. Check that https://github.com/SillyCrap/SillyPad-downloads/releases/latest shows those three files.
5. Only then make SillyPad private: **Settings → General → Danger Zone → Change visibility → Private**.

The privacy policy's public address (for Play Console) is
`https://github.com/SillyCrap/SillyPad-downloads/blob/main/privacy-policy.md`.

## 3. Upload key → GitHub secrets (one time)
Google signs the app for users; you sign uploads with your own **upload key** (`sillypad-upload.jks`).
Keep the key file and its password safe (password manager or private cloud folder). Every update needs the same key.
If it's ever lost, Google can reset the upload key from Play Console (it takes a few days).

Let GitHub build with it:
**github.com/SillyCrap/SillyPad → Settings → Secrets and variables → Actions → New repository secret**, twice:
- `UPLOAD_KEYSTORE_PASSWORD`: the key's password
- `UPLOAD_KEYSTORE_BASE64`: the key file as one line of base64 text
  (to make it yourself: `base64 -w0 sillypad-upload.jks` on Linux/macOS, or
  `[Convert]::ToBase64String([IO.File]::ReadAllBytes("sillypad-upload.jks"))` in PowerShell)

## 4. Get the signed app bundle (.aab)
Play bundles are never put on public releases. Each release (and **Actions → Build Play bundle (private draft) → Run workflow**)
puts `SillyPad-play-<version>.aab` on a **draft release called "Play bundles (private draft)"**. GitHub shows drafts only to you:
open the repo's **Releases** page while signed in, and it's at the top. **Never publish that draft.**
For every update, raise `versionCode` (and `versionName`, plus `VERSION` in `bridge/sillypad_net.py`) first.
Play rejects a repeated `versionCode`.

To build it on your own computer instead: put the key next to `settings.gradle.kts`, create `keystore.properties`
(`storeFile=sillypad-upload.jks`, `storePassword=…`, `keyAlias=upload`, `keyPassword=…`), and run `./gradlew bundleRelease`.
Both files are git-ignored.

## 5. Create the app in Play Console
**Create app** → name `SillyPad – Touchpad & Gamepad`, default language English, **App**, **Free**, accept the declarations.
Leave **Play App Signing** on (the default).

## 6. Store listing
**Grow users → Store presence → Main store listing:** paste the texts from `store/listing.md`, then upload:
- App icon: `store/icon-512.png`
- Feature graphic: `store/feature-graphic.png`
- **Phone screenshots (at least 2):** on your phone, open SillyPad and take screenshots (power + volume down) of
  1. the touchpad and keyboard, 2. the menu open, 3. a layout with on-screen buttons, 4. the Mouse & touchpad settings.
  Landscape is fine. Close any personal notifications first.

## 7. App content (Policy → App content)
| Section | Answer |
|---|---|
| Privacy policy | the GitHub link from step 2 |
| Ads | No ads |
| App access | **All functionality is available without special access.** Add instructions for reviewers: *"SillyPad controls a computer running the free SillyPad Bridge (Windows/Steam Deck). Without a computer, reviewers can still use every screen: touchpad, keyboard, layouts, button editor, settings and effects. Setup: in the app, menu → Set up your PC."* |
| Content rating | Fill in the questionnaire: category **Utility, Productivity, Communication, or Other**; answer **No** to violence, sexual content, language, controlled substances, gambling, and user-to-user communication or sharing within the app. Expected rating: Everyone / PEGI 3. |
| Target audience | **13 and over** (it's not designed for children, which keeps it out of the stricter Families program) |
| News app / COVID / Government / Financial / Health | No |
| **Data safety** | see below |

### Data safety answers
- **Does your app collect or share any of the required user data types?** → **No.**
  - Reasoning: input goes only from the phone to the user's own computer, on the user's own network, at the user's request.
    Layouts and settings stay on the phone. There are no accounts, analytics, ads or crash reporting sent anywhere.
    The camera image for QR scanning is processed on the device and never stored or sent.
- Is all user data encrypted in transit? → Not applicable when no data is collected.
- Do you provide a way for users to request deletion? → Not applicable (nothing is collected). Uninstalling removes everything.

Read Google's definitions in the form as you go. If anything you add later sends data anywhere (crash reporting, analytics), these answers must change.

## 8. Closed test (required for new personal accounts)
1. **Test and release → Testing → Closed testing → Create track** (or use "Alpha").
2. **Testers:** create an email list with your testers' Google account emails (or use a Google Group).
3. **Create release** → upload `app-release.aab` → release notes (e.g. "First test release") → **Review and roll out**.
4. Share the **opt-in link** from the Testers tab. Each tester opens it, taps **Become a tester**, then installs from Play.
5. Keep at least 12 opted in for 14 days. Ask them to really use it, because Google asks about the test when you apply for production.

## 9. Go live
After 14 days: **Dashboard → Apply for production access**, answer the questions about your test, and wait for approval
(often a few days). Then **Production → Create release**, using the same `.aab` or a newer one → roll out.
New apps go through review, which can take a few days.

---

### Things worth knowing
- **App ID:** the app is `io.github.sillycrap.sillypad`. It can't change after the first upload. The SillyPad you
  installed earlier (`com.sillypad`) is treated as a different app; uninstall it once you install the Play version.
- **Windows SmartScreen:** SillyPadBridge.exe isn't code-signed, so Windows may say "Windows protected your PC" the
  first time (More info → Run anyway). A code-signing certificate removes that, but it costs money and is optional.
- **Name check:** search Google Play for "SillyPad" before publishing. If another app already uses the name,
  a different title avoids confusion (and possible trademark problems).
- **Android 16:** the app targets API level 36, as Google Play requires for new apps and updates since 31 August 2026.
