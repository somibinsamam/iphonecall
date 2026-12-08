# PhoneBridge 2.0 — use your Xiaomi's SIM from your iPhone

Your SIM stays in the **Xiaomi 11T**, which sits at home connected to Wi-Fi. Your **iPhone** gets the calls and SMS over the internet:

- **Incoming calls** ring on the iPhone. You answer, talk, and hang up there.
- **Outgoing calls**: dial on the iPhone, and the call goes out from your Xiaomi's number.
- **SMS** arrive on the iPhone (and in Telegram), and you can send SMS from the iPhone.
- **Telegram alerts** for every call and SMS, with an **Answer on iPhone** button.

```
Caller ──mobile network──► Xiaomi (SIM, loudspeaker + mic) ══internet, encrypted══► iPhone web app
```

**How the audio works (please read):** Android doesn't let apps tap into call audio directly. So PhoneBridge answers the call on the **Xiaomi's loudspeaker**, listens with its microphone, and plays your voice from the loudspeaker. Expect quality like a speakerphone. Keep the Xiaomi in a **quiet room**. Phones handle this differently, so step F helps you tune it.

Everything is encrypted end to end (AES-256 for messages, DTLS-SRTP for audio). The servers in between only see scrambled data.

---

## What you need
- A free **GitHub** account (to build the app and host the iPhone page)
- **Telegram** on your iPhone
- The Xiaomi on **Wi-Fi** (recommended) or mobile data, kept charging

---

## A. Put the project on GitHub (about 10 minutes, once)
1. Sign in at github.com → **New repository** → name it `PhoneBridge` → choose **Public** → **Create**.
   (The code contains no secrets; your keys stay on your phones.)
2. Click **uploading an existing file**, drag in **everything** from this folder, including the hidden `.github` folder, then **Commit**.
   *Tip:* on a Mac press `Cmd+Shift+.` in Finder to see hidden folders.
3. **Build the Android app:** open the **Actions** tab. Wait for **Build APK** to turn green (about 5 minutes). Open the run, then download **PhoneBridge-apk** at the bottom. Unzip it to get `app-debug.apk`.
   If the Actions tab shows no workflow, the hidden `.github` folder didn't upload. Upload it again. If the build turns red, copy the error and send it to Claude.
4. **Publish the iPhone page:** go to **Settings → Pages**. Under *Build and deployment*, choose **Deploy from a branch** → branch **main** → folder **/docs** → **Save**.
   After a minute your page is live at `https://YOUR-GITHUB-NAME.github.io/PhoneBridge/`. Note this address.

## B. Telegram bot (iPhone, 3 minutes)
1. In Telegram open **@BotFather** → `/newbot` → follow the steps → copy the **token**.
2. Open your new bot and press **Start**. It can't message you until you do.
3. Open **@userinfobot**. The **Id** number it shows is your **chat ID**.

## C. Install on the Xiaomi
1. Copy `app-debug.apk` to the Xiaomi and install it. Allow "install unknown apps" if asked.
2. Open **PhoneBridge** and tap the setup buttons **1 → 6** in order:
   1. **Allow permissions**: allow everything.
   2. **Make PhoneBridge the default Phone app**: required for calls to work.
   3. **Turn on PhoneBridge in Accessibility**: on many phones this is what lets it hear calls. It reads nothing on your screen.
   4. **Let it run in the background**: choose Allow.
   5. **Xiaomi: turn on Autostart.**
   6. **Xiaomi: allow pop-ups and lock screen**: turn on *Display pop-up windows while running in the background* and *Show on Lock screen*.
3. Also on the Xiaomi: Settings → Apps → PhoneBridge → Battery saver → **No restrictions**. Then open Recent apps, long-press PhoneBridge and tap the 🔒 lock.
4. Fill in **Telegram** (token + chat ID) and the **iPhone web app address** from step A4. Tap **Save and restart gateway**.
5. The Status box should show all ✅, ending with "Gateway connected".

## D. Pair the iPhone
1. On the Xiaomi tap **Send pairing link to Telegram**.
2. On the iPhone, open the message. Long-press **Open PhoneBridge** → **Open in Safari**.
3. In Safari tap **Share → Add to Home Screen**. From now on, open PhoneBridge from the home screen icon.
   If the home screen app says *Not paired*, copy the link from Telegram and paste it into the box.
4. Tap the yellow bar once to turn on the ringtone. The top right should say **Xiaomi online**.

## E. Test it
- From another phone, **call your Xiaomi's number**. It rings on the iPhone (if PhoneBridge is open) and Telegram shows **📞 Answer on iPhone**. Answer and talk.
- On the iPhone call screen, the **"Sound from the Xiaomi"** bar shows what the Xiaomi's microphone hears.
- Dial a number on the iPhone keypad. The call goes out from the Xiaomi.
- Send yourself an SMS and reply from the **Messages** tab.

## F. If something doesn't work

| Problem | Fix |
|---|---|
| You hear nothing and the "Sound from the Xiaomi" bar stays empty | Make sure step C2.3 (Accessibility) is on. In the Xiaomi app under **Call audio**, try another **capture source** (Microphone, then Voice communication, then Camcorder). Tap Save, then test again. |
| The caller can't hear you | Under **Call audio**, set **Play iPhone voice as: Media**. Make sure nothing covers the Xiaomi's speaker or mic. |
| Strong echo | Keep **Echo cancelling** on. Try turning on the phone's built-in echo cancelling too. Use earphones on the iPhone. |
| "Could not connect audio between the phones" | Some mobile networks block direct connections. Make a free account at **metered.ca/stun-turn** (20 GB/month free, hundreds of hours of calls). In the Xiaomi app under **Connection**, enter the TURN URL from your dashboard, e.g. `turn:standard.relay.metered.ca:80,turn:standard.relay.metered.ca:443?transport=tcp`, plus your username and password. Tap Save, then **Send pairing link** again and reopen it on the iPhone. |
| iPhone shows "Xiaomi offline" | Check the Xiaomi's internet. Redo steps C2.4–C2.6 and C3, because Xiaomi kills background apps. |
| No Telegram alerts | Tap **Send test message** in the Xiaomi app. Make sure you pressed **Start** in your bot. |
| Call sound is quiet on the iPhone | Use AirPods or earphones. Safari decides which iPhone speaker to use. |

**Updating:** upload the changed files to GitHub. A new APK builds automatically. Install it over the old one; your settings stay.

## Good to know
- Calls ring on the iPhone only while the PhoneBridge page is open. Otherwise, the Telegram alert takes you straight to the call. Answer within about 30 seconds.
- During a call, keep the PhoneBridge page on screen. iPhones pause web pages that are in the background.
- One call at a time goes to the iPhone. A second caller rings on the Xiaomi.
- Anyone with your pairing link can use your line. Keep it private. If it leaks, tap **Reset pairing** and pair again.
- The signal server (HiveMQ public, by default) only passes small encrypted messages. You can switch to EMQX or your own server under **Connection**.
