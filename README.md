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
| `-data` | where users, chats and sessions are stored |
| `-firebase-project <id>` | turns on real SMS sign-in with Firebase Phone Auth |
| `-dev-otp` | **testing only**: sign-in codes are printed in the server log instead of sent by SMS |

On Windows allow `callingapp-server.exe` through the firewall (private networks) so phones on
the same Wi-Fi can reach it. The app's sign-in screen has a "Server" link to set `host:port`.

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
