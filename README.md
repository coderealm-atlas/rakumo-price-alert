# Rakumo Price Alert Android

Android client for Rakumo price alerts.

The phone is not the market-data monitor. Price monitoring and alert decisions
run on the Rakumo server side; Android manages alert subscriptions and receives
push notifications. This avoids relying on foreground services, WebSockets, or
local alarms that stop working reliably when the screen is off.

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
POST /apiv1/me/price-alert/push-devices
```

The APK must not contain Getui `APPKEY` or `MASTERSECRET`; those belong on the
server side only.

Published APK builds should pass `GETUI_APPID` or keep it in
`~/.rakumo-secrets.yml`; otherwise the phone cannot obtain a Getui CID and app
push delivery will never work.
