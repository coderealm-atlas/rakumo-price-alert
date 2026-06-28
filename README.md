# Rakumo Price Alert Android

Android client for Rakumo price alerts.

## Getui Push

The app integrates Getui Android SDK `3.3.13.0`. Build with the Getui app id
from the Getui console:

```bash
./gradlew assembleDebug -PGETUI_APPID=<getui-app-id>
```

The APK package name is `cn.rakumo.pricealert`. After the SDK returns a Getui
CID, the app stores it locally and reports it to the configured server with the
logged-in bearer token:

```text
POST /api/push-devices
```

The APK must not contain Getui `APPKEY` or `MASTERSECRET`; those belong on the
server side only.
