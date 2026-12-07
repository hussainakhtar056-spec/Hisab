# Hisab

A voice-first Android app, in Urdu only, for Ashfaq Memon to run his livestock business from home without looking at the screen.

He says **"Hey Google, open Hisab"**. The app greets him by name, tells him what changed since last time, and then he simply talks to it:

- *How many animals do I have? How many are with Ahmed?*
- *How much has gone on feed this month? What is the profit with Bilal?*
- *Add two goats bought for forty thousand, with Ahmed.* (it repeats the details back and saves only after he says yes)
- *Remove that expense* / *bring back what I removed*

## How it works

| Part | What it uses | Cost |
| --- | --- | --- |
| Listening | The phone's own Google speech recognition, set to Urdu (ur-PK) | Free |
| Understanding and answers | Claude Haiku through the Anthropic API | Well under $1 a month |
| Speaking | The phone's own Urdu voice | Free |
| Records | One file on the phone, a daily copy kept for 14 days, plus Android's Google backup | Free |

Totals, profit and the 50-50 split are calculated in the app's code, not by the AI, so the numbers are always exact.

## Setup (once, by the family)

1. Install `Hisab.apk` from the latest release on Ashfaq's phone.
2. Open it. The setup screen asks for the Anthropic API key (from console.anthropic.com, with a monthly limit set) and his name.
3. Allow the microphone.
4. If it does not speak Urdu, tap the Urdu voice button on the setup screen and download the Urdu voice.
5. To open setup again later, press and hold the small settings button at the bottom of the main screen.

Tapping anywhere on the screen stops the voice and starts listening.

## Building

Every push to `main` builds the APK on GitHub Actions. The signing key is stored encrypted in `app/hisab-release.jks.enc` and unlocked with the `HISAB_SIGNING_PASSWORD` repository secret, so every update installs over the old app and keeps his records. Without that secret the build is a test build only.
