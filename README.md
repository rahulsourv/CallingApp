# Callingapp

Chat like WhatsApp, video calls as sharp as Discord. Android app plus a small Go server.
Everything media-related is our own code: hardware H.264/HEVC through MediaCodec, our own
UDP transport (NACK, pacing, keyframe requests), direct peer-to-peer paths with relay fallback,
and Discord-style screen sharing.

```
android/   Kotlin app (no UI or networking frameworks)
server/    Go server: accounts, chat sync over WebSocket, call signalling, UDP relay
RESEARCH.md  Notes on why video calls look bad and how we get high quality on Wi-Fi
```

## Run the server

Needs Go 1.27+.

```
cd server
go build -o callingapp-server.exe .
./callingapp-server.exe -addr :8080 -relay 7001 -data data.json -dev-otp
```

| Flag | Meaning |
|---|---|
| `-addr` | HTTP and WebSocket port (default `:8080`) |
| `-relay` | UDP relay port for calls that can't connect directly (default `7001`) |
| `-data` | JSON file for users, chats and sessions when no MongoDB is set |
| `-mongo <uri>` | store everything in MongoDB instead (or env `MONGODB_URI`) |
| `-firebase-project <id>` | turns on real SMS sign-in with Firebase Phone Auth |
| `-dev-otp` | **testing only**: sign-in codes are printed in the server log instead of sent by SMS |

On Windows allow `callingapp-server.exe` through the firewall (private networks) so phones on
the same Wi-Fi can reach it. The app's sign-in screen has a "Server" link to set `host:port`
(or `https://…` for a hosted server).

Every setting can also come from the environment: `PORT`, `MONGODB_URI`, `MONGODB_DB`,
`RELAY_UDP_PORT` (`0` = no UDP relay) and `FIREBASE_PROJECT`.

## Host it on Render + MongoDB Atlas (free)

1. **MongoDB Atlas:** create a free cluster at mongodb.com/atlas. Under *Database Access* add a
   user with a strong password. Under *Network Access* allow `0.0.0.0/0` (Render's free plan has no
   fixed IP). Copy the connection string (*Connect → Drivers*), something like
   `mongodb+srv://USER:PASSWORD@cluster0.xxxxx.mongodb.net/`.
2. **Render:** *New → Blueprint*, pick this GitHub repo. Render reads `render.yaml` and asks for
   `MONGODB_URI`: paste the Atlas string there (never commit it to git).
3. When the deploy is live, open `https://<your-service>.onrender.com/health`; it should say `ok`.
4. **App:** on the sign-in screen tap the Server link and enter `https://<your-service>.onrender.com`,
   or build it in: set `callingapp.server=https://<your-service>.onrender.com` in
   `android/gradle.properties` and rebuild.

What to know about Render's free plan:

- **No UDP.** Calls first try to connect phone-to-phone (best quality, works on the same Wi-Fi and
  on many home networks). When that fails, media goes through the server over a secure WebSocket,
  capped at 2.5 Mbps, so quality and delay are worse than direct. A VPS with UDP is the upgrade path.
- **It sleeps after 15 minutes without traffic.** The first request after that takes about a
  minute, so the app shows "connecting" for a while.
- **Bandwidth:** relayed video counts against the free plan's outbound allowance (about
  2 GB per hour of relayed video call, both directions together).
- Phone sign-in on the hosted server needs Firebase (`FIREBASE_PROJECT`); without it use email sign-in.
  Never turn on `-dev-otp` on a public server.

## Push notifications (messages and calls while the app is closed)

Android cuts a backgrounded app's network, so the server wakes phones with Firebase Cloud Messaging
(free, no billing needed). The app registers its push token by itself; the server needs permission to send:

1. Firebase console > Project settings > **Service accounts** > **Generate new private key**. Keep the file private.
2. Render dashboard > the callingapp service > **Environment** > add `FIREBASE_SERVICE_ACCOUNT` and paste
   the whole JSON file as the value. Save; Render redeploys.
3. `GET /api/auth/config` then shows `"push": true`.

Messages to a phone whose app isn't on screen come as notifications; a call to a sleeping phone waits up
to 40 s for it to wake and connect, then rings full screen.

## Build the app

Needs Android Studio (or its bundled JDK) and the Android SDK.

```
cd android
./gradlew assembleDebug
```

The APK lands in `android/app/build/outputs/apk/debug/app-debug.apk`.

## Phone-number sign-in

Sign-in is phone number → 6-digit code → your name.

- **With Firebase (real SMS).** The app asks Firebase to send the SMS. After the code is
  entered, Firebase gives the app an ID token. Our server checks that token's signature
  against Google's public keys and reads the verified phone number from it. The server never
  sees or sends the SMS.
- **Dev mode.** If the server runs with `-dev-otp` and there's no Firebase, codes are printed in
  the server log. This is only for emulators and testing.

## Email sign-in

The second option on the login screen: **Continue with email**. People create an account with an
email and a password (8+ characters), then add their name. It is always on and needs no SMS setup.
Passwords are stored only as salted PBKDF2-SHA256 hashes, and an email is locked for 15 minutes
after 8 wrong passwords. Email addresses are not verified yet (no confirmation mail is sent).

### Setting up Firebase

1. Go to https://console.firebase.google.com and create a project. Analytics is not needed.
2. Add an Android app with package name `com.callingapp`.
3. Add the app's SHA-1 and SHA-256 fingerprints. Without them Android can't verify the app and
   SMS sign-in fails. Get them with:
   ```
   cd android
   ./gradlew signingReport
   ```
4. Download `google-services.json` and put it at `android/app/google-services.json`. It's in
   `.gitignore`, so it won't be committed. The build turns Firebase on by itself when the file
   is present.
5. In the console, open **Authentication → Sign-in method** and enable **Phone**.
   - Optional: under **Phone numbers for testing**, add fake numbers with fixed codes so you can
     test without real SMS.
6. Start the server with `-firebase-project <your-project-id>`. You can find the ID in the
   console under Project settings.

Firebase's free plan includes a limited number of SMS a day. Above that, it needs the
pay-as-you-go Blaze plan.
