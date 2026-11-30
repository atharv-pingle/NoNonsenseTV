<div align="center">

# No Nonsense TV

**A fast, ad-free home screen for Google TV and Android TV — built for Markets, Weather, and your Apps.**

Live Nifty 50, Bank Nifty, Gold, Silver & NASDAQ · Weather with AQI & Rain Alerts · 1-Line Market News · Dynamic Ambient Light

[**Download Latest APK**](https://github.com/atharv-pingle/no-nonsense-tv/releases/latest) · [Features](#features) · [Install](#install) · [Build from Source](#build-from-source)

<img src=".github/preview.png" width="880" alt="No Nonsense TV home screen showing Clock, Weather with AQI & Rain status, Markets (Nifty 50, Bank Nifty, Gold, Silver, NASDAQ), and Dynamic Ambient Light">

</div>

## Features

- **Zero Ads & Bloat:** Replaces the sponsored stock Google TV / Android TV launcher with a clean, native 60 fps canvas interface.
- **Live Markets (IST Market-Hours Aware):**
  - **Nifty 50**, **Bank Nifty**, **Gold (24K / 10g)**, **Silver (1kg)**, and **NASDAQ** with custom monochrome vector logos and 24h `%` change pills.
  - Automatically refreshes every **1 min** during NSE hours (09:15–15:30 IST), **2 min** during MCX hours (09:00–23:30 IST), and **15 min** off-hours.
- **Weather, AQI & Rain Alert:**
  - Live temperature, 6-hour forecast, sunrise/sunset, **US AQI** badge, and **Rain Alert** (`Rain at <time>` or `No rain · 6h`) via Open-Meteo (no API key required).
- **1-Line Market News Ticker:** Rotating business and market headlines right above your app shelf.
- **Dynamic Ambient Light:** Smooth radial background glow that shifts to match the brand color of the app you select on the shelf.
- **TV Inputs, Audio Output & Remote Keys:**
  - Supports all TV passthrough inputs (HDMI, Component, AV/Composite, DisplayPort, VGA, S-Video, SCART, DVI) with HDMI-CEC device names.
  - 1-click **Audio Output** shortcut in the bottom drawer (press **Down** from the shelf).
  - Supports remote app-button remapping and Gear/Settings key interception across TCL, Sony, Vestel, Formovie, KTC, and VU/Hisense TVs.
- **Day & Night + OLED Mode:** Follows your local sunset/sunrise automatically, with an optional pure-black **OLED Black Mode** in Home Settings.

## Install

1. Download **`NoNonsenseTV.apk`** from the [Releases](https://github.com/atharv-pingle/no-nonsense-tv/releases/latest) page.
2. Enable **USB / Network Debugging** on your Android TV / Google TV (*Settings → System → About → tap OS build 7 times → Developer options*).
3. Install via ADB from your computer:
   ```bash
   adb connect <TV_IP>:5555
   adb install -r NoNonsenseTV.apk
   ```
4. Open **No Nonsense TV** on your TV → **Home Screen** → **No Nonsense TV**.

## Build from Source

Requires **JDK 17+** and **Android SDK Build-Tools 34** (`platforms;android-34`):

```bash
cp config.example.properties config.properties
# Edit config.properties with your city, latitude, and longitude
./build.sh
```
