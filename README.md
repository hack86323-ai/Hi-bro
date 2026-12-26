# Hi Bro: a voice assistant for Android

Say **"hi bro"**, wait for the beep, and ask.

| Part | Tool |
|---|---|
| Wake word and speech to text | Vosk (offline, on the phone) |
| Commands and AI answers | Python (run on Android by Chaquopy) + Gemini API |
| Microphone, phone actions, screen | Java / Android |
| Spoken replies | Android text-to-speech |

## How "not always working" works

No app can hear "hi bro" with the microphone off. So while Hi Bro is turned on:

* **Asleep:** only a small offline wake word check listens. Nothing is saved or sent.
* **Awake (after "hi bro"):** Python runs your command, the internet is used if needed, the reply is spoken, and it goes back to sleep.
* **Off:** say "hi bro" then "stop listening", or tap **Turn off**. The microphone is released.

Android shows a notification and a green mic dot while it is turned on. You can also tick
**Listen only while the screen is on**. It does not start by itself after a restart: open it and tap **Turn on**.

## Get it on your phone

You need to build the APK once. Android 7 or newer.

### Option A: GitHub builds it (nothing to install on a computer)

1. Create a GitHub repository and put all these files in it, keeping the folders.
   The `.github` folder is hidden on some computers. Make sure it is uploaded too.
2. Open the **Actions** tab, choose **Build APK**, and run it (it also runs on every push).
3. When it finishes, download **HiBro-apk**, unzip it, and open `app-debug.apk` on your phone.
   Allow "install unknown apps" when asked.

### Option B: Android Studio

1. Install Android Studio and Python 3.11.
2. Open this folder and wait for the sync to finish.
3. Turn on USB debugging on the phone, connect it, and press **Run**.

The first build downloads the speech model (about 40 MB).

## First run

1. Tap **Turn on** and allow the microphone and notifications.
2. Tap **Allow opening apps** and switch it on for Hi Bro. Without this, Android blocks opening apps, alarms and timers.
3. For general questions, create a free key at https://aistudio.google.com/apikey and paste it in.

## Commands

| Say | What happens |
|---|---|
| what time is it / what's the date | speaks it |
| what is the battery level | speaks it |
| open YouTube / WhatsApp / camera | opens the app |
| turn on the torch / turn off the torch | torch |
| set a timer for five minutes | starts a timer |
| set an alarm for six thirty a m | sets an alarm |
| call nine eight seven ... | opens the dialer with the number (you press call) |
| play ... / search ... / navigate to ... | YouTube, Google, Maps |
| stop listening | turns the assistant off |
| anything else | asks Gemini |

Add your own in `app/src/main/python/brain.py`, inside `handle_command`. To try it on a computer:
`python app/src/main/python/brain.py`. Tests: `python -m unittest discover -s tests`.

## Problems

| Problem | Fix |
|---|---|
| "Allow opening apps" switch is greyed out | Phone Settings > Apps > Hi Bro > ⋮ > Allow restricted settings |
| Stops after a while (Xiaomi, Vivo, Oppo, Realme, Samsung) | Set the app's battery use to "Unrestricted" |
| Xiaomi does not open apps | Also allow "Display pop-up windows while running in background" |
| Does not wake | Pause briefly after "hi bro"; speak toward the phone |
| Wakes by mistake | Words like "bye bro" sound very close; see `ACCEPTED` in `VoiceSession.java` |
| Poor recognition of your accent | In `gradle.properties` try `voskModel=vosk-model-small-en-in-0.4` and rebuild (not tested here) |
| "App not installed" when updating a GitHub build | Uninstall the old one first |

To change the wake word, edit `GRAMMAR`, `WAKE_PREFIX`, `ACCEPTED` and `WAKE_AT_START` in `VoiceSession.java`.

## Limits

* English only. The small offline model makes mistakes, especially with names.
* Opening things needs an unlocked phone to be seen.
* Listening all the time it is on uses battery.
* Gemini receives the text of general questions (not your audio). On the free tier Google may use it to improve its products.

## iPhone

This app is Android only. An iPhone (iOS 18 or newer) can do the wake phrase itself, with no app running:
**Settings > Accessibility > Vocal Shortcuts > Set Up**, type "hi bro", and attach it to a Siri request or a Shortcut.

## What has been tested

* The Python brain: unit tests (AI calls simulated, not made against the real service).
* The wake word and command code (`VoiceSession.java`): run on a computer with computer-generated voices.
* The Android code: type-checked against the Android, Vosk and Chaquopy sources.
* **Not yet done:** building the full APK and running it on a real phone.
