package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.NumberFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Optional crypto prices (Binance, every 5 min) and weather/sunrise/sunset (Open-Meteo, every 30 min), cached
 * so the screen opens with numbers. Only fetched while the home screen or the screensaver is visible (the screen asks).
 * Neither source needs a key. Location and currency come from config.properties.
 */
final class HomeData {
    static final String[] COINS = {"NIFTY", "BANKNIFTY", "GOLD", "SILVER", "NASDAQ"};
    static final String[] COIN_NAMES = {"Nifty 50", "Bank Nifty", "Gold (10g)", "Silver (1kg)", "NASDAQ"};
    private static final String CURRENCY = Config.CURRENCY.trim().toUpperCase(Locale.ROOT);
    private static final String WEATHER_QUERY = "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min,sunrise,sunset"
            + "&hourly=temperature_2m,weather_code,is_day&timezone=auto&forecast_days=2";

    private static String weatherPlace() {
        return Prefs.latitude() + "," + Prefs.longitude();
    }

    private static String weatherUrl() {
        return "https://api.open-meteo.com/v1/forecast?latitude=" + Prefs.latitude() + "&longitude=" + Prefs.longitude() + WEATHER_QUERY;
    }
    private static final long PRICES_EVERY = 5 * 60_000L, WEATHER_EVERY = 30 * 60_000L, NEWS_EVERY = 15 * 60_000L;
    private static final TimeZone IST = TimeZone.getTimeZone("Asia/Kolkata");

    /** True during NSE equity hours (Mon-Fri 09:15-15:30 IST). */
    static boolean isNseOpen() {
        java.util.Calendar cal = java.util.Calendar.getInstance(IST);
        int dow = cal.get(java.util.Calendar.DAY_OF_WEEK);
        if (dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY) return false;
        int mins = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE);
        return mins >= 9 * 60 + 15 && mins <= 15 * 60 + 30;
    }

    /** True during MCX commodity hours for Gold/Silver (Mon-Fri 09:00-23:30 IST). */
    static boolean isMcxOpen() {
        java.util.Calendar cal = java.util.Calendar.getInstance(IST);
        int dow = cal.get(java.util.Calendar.DAY_OF_WEEK);
        if (dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY) return false;
        int mins = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE);
        return mins >= 9 * 60 && mins <= 23 * 60 + 30;
    }

    /** Market-aware refresh interval: 1 min during NSE hours, 2 min during MCX hours, 15 min off-hours. */
    static long pricesInterval() {
        if (isNseOpen()) return 60_000L;
        if (isMcxOpen()) return 2 * 60_000L;
        return 15 * 60_000L;
    }
    interface Listener { void onData(); }

    static int coinCount() {
        return Prefs.quotes() ? active().length : 0;
    }

    private static volatile int[] activeCoins;
    private static volatile int activeVersion = -1;

    static int[] active() {
        int[] a = activeCoins;
        if (a != null && activeVersion == Prefs.version) return a;
        int n = 0;
        int[] tmp = new int[COINS.length];
        for (int i = 0; i < COINS.length; i++) if (Prefs.coin(i)) tmp[n++] = i;
        a = java.util.Arrays.copyOf(tmp, n);
        activeCoins = a;
        activeVersion = Prefs.version;
        return a;
    }

    /** Settings changed (city, coins): fetch again now. */
    void settingsChanged() {
        pricesAt = 0;
        weatherAt = 0;
        pricesFailedAt = 0;
        weatherFailedAt = 0;
    }

    static String coinName(int i) {
        return i >= 0 && i < COIN_NAMES.length ? COIN_NAMES[i] : "";
    }

    static final class Weather {
        double temp = Double.NaN, max = Double.NaN, min = Double.NaN;
        int code = -1;
        int aqi = -1;
        boolean isDay = true;
        long sunrise, sunset;   // today's, in epoch ms
        String rainAlert = "";
        // Next hours (starting at the next full hour): time, temperature, code and day/night.
        final List<Long> hours = new ArrayList<>();
        final List<Double> hourTemp = new ArrayList<>();
        final List<Integer> hourCode = new ArrayList<>();
        final List<Boolean> hourDay = new ArrayList<>();
    }

    private static HomeData instance;

    static synchronized HomeData get(Context c) {
        if (instance == null) instance = new HomeData(c.getApplicationContext());
        return instance;
    }

    final double[] prices = {Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
    /** 24 h change (%), in the same order. */
    final double[] changes = {Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
    volatile long pricesAt, weatherAt, newsAt;
    volatile Weather weather = new Weather();
    volatile List<String> headlines = new ArrayList<>();

    private final SharedPreferences cache;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    private volatile boolean fetchingPrices, fetchingWeather, fetchingNews;
    private volatile long pricesFailedAt, weatherFailedAt, newsFailedAt;

    private HomeData(Context c) {
        cache = c.getSharedPreferences("homedata", Context.MODE_PRIVATE);
        try {
            if (Prefs.quotes()) {
                String p = cache.getString("prices", null);
                if (p != null) parsePrices(p);
                pricesAt = cache.getLong("pricesAt", 0);
            }
            String w = cache.getString("weather", null);
            // The cached forecast is for the city it was fetched for; another city means fetch again.
            if (w != null && weatherPlace().equals(cache.getString("weatherPlace", ""))) {
                weather = parseWeather(w);
                weather.aqi = cache.getInt("aqi", -1);
                weatherAt = cache.getLong("weatherAt", 0);
            }
        } catch (Exception ignored) {}
    }

    void addListener(Listener l) { if (!listeners.contains(l)) listeners.add(l); }
    void removeListener(Listener l) { listeners.remove(l); }

    /** Fetches whatever is stale. The screen calls this when it appears and every minute while it's visible. */
    void refreshIfStale() {
        long now = System.currentTimeMillis();
        // A negative age (the TV's clock went back) counts as stale: otherwise the data would freeze.
        if (!fetchingPrices && coinCount() > 0 && (now - pricesAt > pricesInterval() || now < pricesAt) && !failedRecently(pricesFailedAt, now)) {
            fetchingPrices = true;
            io.execute(() -> {
                try {
                    fetchMarketQuotes();
                    pricesAt = System.currentTimeMillis();
                    cache.edit().putString("prices", serializePrices()).putLong("pricesAt", pricesAt).apply();
                    notifyListeners();
                } catch (Exception e) {
                    pricesFailedAt = System.currentTimeMillis();
                    AppLog.w("market prices: " + e.getMessage());
                } finally {
                    fetchingPrices = false;
                }
            });
        }
        if (!fetchingWeather && ((now - weatherAt > WEATHER_EVERY || now < weatherAt) || weather.aqi < 0) && !failedRecently(weatherFailedAt, now)) {
            fetchingWeather = true;
            io.execute(() -> {
                try {
                    String body = get(weatherUrl());
                    Weather nextWx = parseWeather(body);
                    nextWx.aqi = fetchAqi();
                    weather = nextWx;
                    weatherAt = System.currentTimeMillis();
                    cache.edit().putString("weather", body).putLong("weatherAt", weatherAt).putString("weatherPlace", weatherPlace()).putInt("aqi", nextWx.aqi).apply();
                    notifyListeners();
                } catch (Exception e) {
                    weatherFailedAt = System.currentTimeMillis();
                    AppLog.w("weather: " + e.getMessage());
                } finally {
                    fetchingWeather = false;
                }
            });
        }
        if (!fetchingNews && (now - newsAt > NEWS_EVERY || now < newsAt) && !failedRecently(newsFailedAt, now)) {
            fetchingNews = true;
            io.execute(() -> {
                try {
                    List<String> list = fetchNews();
                    if (!list.isEmpty()) {
                        headlines = list;
                        newsAt = System.currentTimeMillis();
                        notifyListeners();
                    }
                } catch (Exception e) {
                    newsFailedAt = System.currentTimeMillis();
                    AppLog.w("news: " + e.getMessage());
                } finally {
                    fetchingNews = false;
                }
            });
        }
    }

    private static boolean failedRecently(long at, long now) {
        return at != 0 && now >= at && now - at < 2 * 60_000L;
    }

    private void notifyListeners() {
        main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onData(); });
    }

    private void fetchMarketQuotes() {
        // 1. Nifty 50 (^NSEI)
        double[] nse = fetchChartQuote("%5ENSEI");
        if (!Double.isNaN(nse[0])) {
            prices[0] = nse[0];
            changes[0] = nse[1];
        }

        // 2. Bank Nifty (^NSEBANK)
        double[] bank = fetchChartQuote("%5ENSEBANK");
        if (!Double.isNaN(bank[0])) {
            prices[1] = bank[0];
            changes[1] = bank[1];
        }

        // 3. USD to INR conversion rate
        double[] fx = fetchChartQuote("USDINR=X");
        double usdInr = !Double.isNaN(fx[0]) ? fx[0] : 86.5;

        // 4. Gold 24K per 10g (including Indian import duty, cess & 3% GST: 1.185 domestic factor)
        double[] gold = fetchChartQuote("GC=F");
        if (!Double.isNaN(gold[0])) {
            prices[2] = Math.round((gold[0] / 31.1034768) * 10.0 * usdInr * 1.185);
            changes[2] = gold[1];
        }

        // 5. Silver per 1kg (including Indian import duty, cess & 3% GST: 1.32 domestic factor)
        double[] silver = fetchChartQuote("SI=F");
        if (!Double.isNaN(silver[0])) {
            prices[3] = Math.round((silver[0] / 31.1034768) * 1000.0 * usdInr * 1.32);
            changes[3] = silver[1];
        }

        // 6. NASDAQ Composite (^IXIC)
        double[] nasdaq = fetchChartQuote("%5EIXIC");
        if (!Double.isNaN(nasdaq[0])) {
            prices[4] = nasdaq[0];
            changes[4] = nasdaq[1];
        }
    }

    private static double[] fetchChartQuote(String symbol) {
        try {
            String url = "https://query1.finance.yahoo.com/v8/finance/chart/" + symbol + "?interval=1d&range=1d";
            String body = get(url);
            JSONObject root = new JSONObject(body);
            JSONObject meta = root.getJSONObject("chart").getJSONArray("result").getJSONObject(0).getJSONObject("meta");
            double price = meta.getDouble("regularMarketPrice");
            double prevClose = meta.optDouble("chartPreviousClose", meta.optDouble("previousClose", price));
            double change = prevClose > 0 ? (price - prevClose) / prevClose * 100.0 : 0.0;
            return new double[]{price, change};
        } catch (Exception e) {
            AppLog.w("fetchChartQuote " + symbol + ": " + e.getMessage());
            return new double[]{Double.NaN, Double.NaN};
        }
    }

    private void parsePrices(String body) throws Exception {
        JSONObject obj = new JSONObject(body);
        JSONArray p = obj.getJSONArray("prices");
        JSONArray ch = obj.getJSONArray("changes");
        for (int i = 0; i < COINS.length && i < p.length(); i++) {
            prices[i] = p.getDouble(i);
            changes[i] = ch.getDouble(i);
        }
    }

    private String serializePrices() {
        try {
            JSONObject obj = new JSONObject();
            JSONArray p = new JSONArray();
            JSONArray ch = new JSONArray();
            for (int i = 0; i < COINS.length; i++) {
                p.put(prices[i]);
                ch.put(changes[i]);
            }
            obj.put("prices", p);
            obj.put("changes", ch);
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private static Weather parseWeather(String body) throws Exception {
        JSONObject o = new JSONObject(body);
        TimeZone zone = TimeZone.getTimeZone(o.optString("timezone", TimeZone.getDefault().getID()));
        Weather w = new Weather();
        JSONObject current = o.getJSONObject("current");
        w.temp = current.getDouble("temperature_2m");
        w.code = current.getInt("weather_code");
        w.isDay = current.optInt("is_day", 1) == 1;
        JSONObject daily = o.getJSONObject("daily");
        w.max = daily.getJSONArray("temperature_2m_max").getDouble(0);
        w.min = daily.getJSONArray("temperature_2m_min").getDouble(0);
        w.sunrise = localTime(daily.getJSONArray("sunrise").getString(0), zone);
        w.sunset = localTime(daily.getJSONArray("sunset").getString(0), zone);
        JSONObject hourly = o.optJSONObject("hourly");
        if (hourly != null) {
            JSONArray times = hourly.getJSONArray("time");
            JSONArray temps = hourly.getJSONArray("temperature_2m");
            JSONArray codes = hourly.getJSONArray("weather_code");
            JSONArray days = hourly.optJSONArray("is_day");
            long now = System.currentTimeMillis();
            for (int i = 0; i < times.length() && w.hours.size() < 6; i++) {
                long at = localTime(times.getString(i), zone);
                if (at <= now) continue;
                int hCode = codes.getInt(i);
                w.hours.add(at);
                w.hourTemp.add(temps.getDouble(i));
                w.hourCode.add(hCode);
                w.hourDay.add(days == null || days.optInt(i, 1) == 1);
                if (w.rainAlert.isEmpty() && isRainCode(hCode)) {
                    w.rainAlert = "Rain at " + hour(at);
                }
            }
            if (w.rainAlert.isEmpty() && !w.hours.isEmpty()) {
                w.rainAlert = "No rain · 6h";
            }
        }
        return w;
    }

    private static boolean isRainCode(int c) {
        return (c >= 51 && c <= 67) || (c >= 80 && c <= 82) || (c >= 95 && c <= 99);
    }

    private static int fetchAqi() {
        try {
            String url = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=" + Prefs.latitude()
                    + "&longitude=" + Prefs.longitude() + "&current=us_aqi";
            JSONObject root = new JSONObject(get(url));
            return root.getJSONObject("current").optInt("us_aqi", -1);
        } catch (Exception e) {
            return -1;
        }
    }

    static String aqiLabel(int aqi) {
        if (aqi < 0) return "";
        if (aqi <= 50) return "AQI " + aqi + " · Good";
        if (aqi <= 100) return "AQI " + aqi + " · Moderate";
        if (aqi <= 150) return "AQI " + aqi + " · Fair";
        if (aqi <= 200) return "AQI " + aqi + " · Unhealthy";
        return "AQI " + aqi + " · Poor";
    }

    private static List<String> fetchNews() throws Exception {
        String xml = get("https://economictimes.indiatimes.com/markets/rssfeeds/1977021501.cms");
        List<String> out = new ArrayList<>();
        org.xmlpull.v1.XmlPullParser xp = android.util.Xml.newPullParser();
        xp.setInput(new java.io.StringReader(xml));
        boolean inItem = false;
        String tag = "";
        int ev = xp.getEventType();
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && out.size() < 6) {
            if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                tag = xp.getName();
                if ("item".equalsIgnoreCase(tag)) inItem = true;
            } else if (ev == org.xmlpull.v1.XmlPullParser.TEXT && inItem && "title".equalsIgnoreCase(tag)) {
                String t = xp.getText();
                if (t != null) {
                    t = t.trim();
                    if (!t.isEmpty()) out.add(t);
                }
            } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG) {
                if ("item".equalsIgnoreCase(xp.getName())) inItem = false;
                tag = "";
            }
            ev = xp.next();
        }
        return out;
    }

    private static long localTime(String iso, TimeZone zone) throws ParseException {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
        f.setTimeZone(zone);
        return f.parse(iso).getTime();
    }

    static List<String[]> findCity(String name) throws Exception {
        String lang = Ui.language.replaceAll("-.*", "");   // Open-Meteo takes the language without the country
        JSONObject o = new JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?count=10&format=json&language=" + lang
                + "&name=" + URLEncoder.encode(name.trim(), "UTF-8")));
        JSONArray results = o.optJSONArray("results");
        List<String[]> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();   // places with the same name, state and country read the same
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject r = results.getJSONObject(i);
            String city = r.optString("name", "");
            if (city.isEmpty() || !r.has("latitude") || !r.has("longitude")) continue;
            StringBuilder label = new StringBuilder(city);
            for (String part : new String[] {r.optString("admin1", ""), r.optString("country", "")}) {
                if (!part.isEmpty() && !part.equals(city)) label.append(", ").append(part);
            }
            if (!seen.add(label.toString())) continue;
            out.add(new String[] {label.toString(), city,
                    String.format(Locale.US, "%.4f", r.getDouble("latitude")), String.format(Locale.US, "%.4f", r.getDouble("longitude"))});
        }
        return out;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; FreeMyTV)");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            c.disconnect();
        }
    }

    /**
     * Night at your location: from sunset to sunrise (like Apple's "Automatic" appearance: the light design darkens).
     * Uses the last weather fetched (it moves ~1 min a day); without data, 6:00 and 18:00.
     */
    boolean isNight(long now) {
        String theme = Prefs.theme();
        if (theme.equals("dark")) return true;
        if (theme.equals("light")) return false;
        long t = Shaders.timeOfDay(now, 0);
        long rise = Shaders.timeOfDay(weather.sunrise, 6 * 60 * 60_000L);
        long set = Shaders.timeOfDay(weather.sunset, 18 * 60 * 60_000L);
        return t < rise || t >= set;
    }

    // MARK: - Formatting

    private static Locale locale() {
        return Ui.locale();
    }

    /** 580.4k · 21.0k · 1.04k · 5.61 (as short as possible; the dollar always with cents). */
    static String price(double v) {
        if (Double.isNaN(v)) return "—";
        if (v >= 10_000) return String.format(locale(), "%.1fk", v / 1000);
        if (v >= 1000) return String.format(locale(), "%.2fk", v / 1000);
        return String.format(locale(), "%.2f", v);
    }

    /** 416.3k · 12.2k · 1.04k · 531 · 5.05: abbreviated, for the price row on the home screen. */
    static String compact(double v) {
        if (Double.isNaN(v)) return "—";
        if (v >= 1000) return String.format(Locale.US, "%.1fk", v / 1000.0);
        if (v >= 100) return String.format(Locale.US, "%.0f", v);
        return String.format(Locale.US, "%.2f", v);
    }

    static String brl(double v) {
        if (Double.isNaN(v)) return "₹ —";
        long rounded = Math.round(v);
        NumberFormat f = NumberFormat.getIntegerInstance(new Locale("en", "IN"));
        return "₹ " + f.format(rounded);
    }

    static String formatQuote(int i, double v) {
        if (i == 4) {
            if (Double.isNaN(v)) return "$ —";
            long rounded = Math.round(v);
            return "$ " + NumberFormat.getIntegerInstance(Locale.US).format(rounded);
        }
        return brl(v);
    }

    /** The weather in words, from Open-Meteo's WMO code. */
    static String condition(int code, boolean day) {
        if (code < 0) return "";
        if (code == 0) return day ? Ui.tr("Clear") : Ui.tr("night|Clear");
        if (code == 1) return day ? Ui.tr("Mostly Sunny") : Ui.tr("Mostly Clear");
        if (code == 2) return Ui.tr("Partly Cloudy");
        if (code == 3) return Ui.tr("Cloudy");
        if (code == 45 || code == 48) return Ui.tr("Fog");
        if (code >= 51 && code <= 57) return Ui.tr("Drizzle");
        if (code == 65 || code == 67 || code == 82) return Ui.tr("Heavy Rain");
        if (code >= 71 && code <= 77 || code == 85 || code == 86) return Ui.tr("Snow");
        if (code >= 95) return Ui.tr("Thunderstorms");
        return Ui.tr("Rain");
    }

    /** "H:24°  L:15°" (in Portuguese, "Máx. 24°  Mín. 15°"), with the given space between the two. */
    static String highLow(Weather wx, String space) {
        return Ui.trf("H:{max}", "max", degrees(wx.max)) + space + Ui.trf("L:{min}", "min", degrees(wx.min));
    }

    /** Celsius or Fahrenheit (config.properties "temperature": C, F, or auto = Fahrenheit in the US). */
    static String degrees(double v) {
        if (Double.isNaN(v)) return "—";
        return Math.round(fahrenheit() ? v * 9 / 5 + 32 : v) + "°";
    }

    private static boolean fahrenheit() {
        String unit = Prefs.temperature();
        if (unit.equals("F")) return true;
        if (unit.equals("C")) return false;
        return "US".equals(Locale.getDefault().getCountry());
    }

    /** "+1.2%" / "−0.8%" (a real minus sign); "+1,2 %" in the languages that space the percent sign. */
    static String change(double v) {
        if (Double.isNaN(v)) return "";
        return Ui.once("change", v, () -> {
            NumberFormat f = NumberFormat.getPercentInstance(locale());
            f.setMinimumFractionDigits(1);
            f.setMaximumFractionDigits(1);
            return (v >= 0 ? "+" : "−") + f.format(Math.abs(v) / 100);
        });
    }

    static String hour(long at) {
        return Ui.once("hour", at, () -> Ui.datePattern("format|h a").format(at));
    }

    /** How long ago the data was fetched, if it's stale (no internet): "12 min ago". */
    static String staleness(long at, long every) {
        if (at == 0) return "";
        long age = System.currentTimeMillis() - at;
        if (age < every * 2) return "";
        long minutes = age / 60_000;
        return minutes < 60 ? Ui.trf("{n} min ago", "n", minutes) : Ui.trf("{n} h ago", "n", minutes / 60);
    }
}
