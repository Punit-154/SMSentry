# Play Console — SMS permissions declaration (SMSentry 1.2.0, versionCode 3)

Where: Play Console → SMSentry → Policy and programs → App content → Sensitive permissions and APIs
→ SMS and Call Log permissions → Manage / Start declaration.

## Core functionality
**Default SMS handler** (replace the previous "Anti-SMS phishing" selection).

## Permissions requested
READ_SMS, RECEIVE_SMS, SEND_SMS, RECEIVE_MMS, READ_MMS, SEND_MMS
(RECEIVE_WAP_PUSH is not declared; MMS arrives via WAP_PUSH_DELIVER to the default handler.)

## Description of core functionality (paste)
SMSentry is a full SMS/MMS messaging app with built-in scam detection. When set as the
default SMS app it receives, stores and displays all SMS and MMS conversations, lets the user
compose and send SMS and picture messages (MMS), reply from notifications and via
"respond via message" from the call screen, search, delete and block numbers. Every incoming
message is checked on-device for scam indicators, and the user can run an on-device AI
"Deep Check" that explains why a message looks fraudulent.

The app asks to become the default SMS app on first launch, before requesting any runtime
permission. While it is not the default SMS app it does not read SMS data and shows a
"Set as default" screen instead. SMS content is processed on the device; only domains found in
links are sent to our server for a WHOIS age lookup when the user runs a Deep Check.

## Video demonstration
Upload `docs/play/smssentry_default_sms_demo.mp4` (40 s, recorded on a Galaxy F41, Android 12)
to YouTube as **Unlisted** and paste the link. It shows: inbox, an SMS conversation with the
picture-message button, Settings → "SMSentry is your default SMS app", and the compose screen.

## Before resubmitting
1. Rotate `SMSSENTRY_API_KEY` on the Cloudflare worker and in local.properties, then rebuild.
2. Create keystore.properties (see app/build.gradle.kts) and run `gradlew bundleRelease`.
3. Upload `app/build/outputs/bundle/release/app-release.aab` (targetSdk 36, versionCode 3).
4. Make sure the Data safety form says domains are shared with the developer's server
   for fraud prevention when the user runs a Deep Check.
