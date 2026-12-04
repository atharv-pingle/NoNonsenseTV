package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fetches IMDb + Rotten Tomatoes rated Movies and Series in India via JustWatch's public GraphQL API
 * (zero API key required), including runtime, posters, and direct Android TV intent:// deep links.
 */
final class CoverFlowCatalog {
    static final class Offer {
        String appName;
        String pkg;
        String deeplink;
        String webUrl;
    }

    static final class Item {
        String id;
        String type;      // "movie" or "series"
        String title;
        String year;
        String rating;    // IMDb e.g. "8.7"
        double score;
        int tomato = -1;  // Rotten Tomatoes %
        String runtime = "";
        String genres;
        String primaryGenre = "";
        String desc;
        String posterUrl;
        int accent = 0xFF2563EB;
        final List<Offer> offers = new ArrayList<>();
    }

    static final String[] ALL_GENRES = {
        "Top Rated", "My List", "Action", "Sci-Fi", "Thriller", "Crime", "Comedy", "Drama", "Mystery", "Adventure"
    };
    static final String[] ALL_LANGS = {"All", "Hindi", "English", "Marathi"};
    static final String[] ALL_PLATFORMS = {"All Apps", "Netflix", "Prime Video", "JioHotstar", "Apple TV", "SonyLIV", "ZEE5"};

    private static final String[] MARATHI_TITLES = {
        "Sairat", "Natsamrat", "Tumbbad", "Fandry", "Court", "Killa", "Me Vasantrao",
        "Harishchandrachi Factory", "Aatmapamphlet", "Vaalvi", "Deool", "Shwaas"
    };

    private static final String JW_URL = "https://apis.justwatch.com/graphql";
    private static final String JW_QUERY =
            "query($country: Country!, $language: Language!, $first: Int!, $filter: TitleFilter) {"
            + " popularTitles(country: $country, first: $first, sortBy: POPULAR, filter: $filter) {"
            + " edges { node { id objectType"
            + " content(country: $country, language: $language) {"
            + " title originalReleaseYear runtime posterUrl shortDescription"
            + " scoring { imdbScore tomatoMeter }"
            + " genres { shortName }"
            + " }"
            + " offers(country: $country, platform: ANDROID_TV) {"
            + " deeplinkURL(platform: ANDROID_TV) standardWebURL package { clearName technicalName }"
            + " }"
            + " } } } }";

    interface Listener {
        void onCatalogUpdated();
    }

    private static CoverFlowCatalog instance;

    static synchronized CoverFlowCatalog get(Context c) {
        if (instance == null) instance = new CoverFlowCatalog(c.getApplicationContext());
        return instance;
    }

    private final SharedPreferences cache;
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<String, List<Item>> memory = new HashMap<>();
    private final Map<String, Bitmap> posters = new HashMap<>();
    private final Map<String, Boolean> loadingPosters = new HashMap<>();
    private final Map<String, Boolean> loadingCats = new HashMap<>();

    private CoverFlowCatalog(Context c) {
        cache = c.getSharedPreferences("coverflow_jw_v1", Context.MODE_PRIVATE);
    }

    void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        main.post(() -> {
            for (Listener l : new ArrayList<>(listeners)) l.onCatalogUpdated();
        });
    }

    synchronized List<Item> myListItems() {
        List<Item> out = parseCache(Prefs.myListJson());
        return out != null ? out : new ArrayList<>();
    }

    synchronized boolean isInMyList(String id) {
        if (id == null) return false;
        for (Item it : myListItems()) if (id.equals(it.id)) return true;
        return false;
    }

    synchronized boolean toggleMyList(Item item) {
        if (item == null || item.id == null) return false;
        List<Item> list = myListItems();
        boolean removed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (item.id.equals(list.get(i).id)) {
                list.remove(i);
                removed = true;
            }
        }
        if (!removed) list.add(0, item);
        Prefs.setMyListJson(serialize(list));
        notifyListeners();
        return !removed;
    }

    List<Item> items(String genre, String lang, String platform, String mediaType, double minScore) {
        if ("My List".equals(genre)) {
            List<Item> saved = myListItems();
            List<Item> out = new ArrayList<>();
            for (Item it : saved) {
                if (!"both".equals(mediaType) && !mediaType.equals(it.type)) continue;
                out.add(it);
            }
            return out;
        }
        String key = genre + "|" + lang + "|" + platform + "|" + mediaType + "|" + minScore;
        List<Item> raw = memory.get(key);
        if (raw == null) {
            String saved = cache.getString(key, null);
            if (saved != null) {
                raw = parseCache(saved);
                memory.put(key, raw);
            }
        }
        long at = cache.getLong(key + "|at", 0);
        if ((raw == null || System.currentTimeMillis() - at > 6 * 3600_000L) && !Boolean.TRUE.equals(loadingCats.get(key))) {
            loadingCats.put(key, true);
            io.execute(() -> fetchCategory(genre, lang, platform, mediaType, minScore, key));
        }
        if (raw == null) return Collections.emptyList();
        List<Item> filtered = new ArrayList<>();
        for (Item it : raw) {
            if (it.score >= minScore && !Prefs.isHiddenTitle(it.id)) filtered.add(it);
        }
        return filtered;
    }

    void searchTitles(String query, final SimilarCallback cb) {
        if (query == null || query.trim().isEmpty()) return;
        io.execute(() -> {
            try {
                List<Item> res = queryJustWatch(null, "All", "All Apps", "both", 0.0, 20, query.trim());
                main.post(() -> cb.onSimilar(res));
            } catch (Exception e) {
                AppLog.w("CoverFlow search: " + e.getMessage());
                main.post(() -> cb.onSimilar(Collections.emptyList()));
            }
        });
    }

    void fetchSimilar(Item base, double minScore, final SimilarCallback cb) {
        if (base == null) return;
        io.execute(() -> {
            try {
                String g = base.primaryGenre.isEmpty() ? "Top Rated" : base.primaryGenre;
                List<Item> res = queryJustWatch(g, "All", "All Apps", base.type, minScore, 15, null);
                List<Item> out = new ArrayList<>();
                for (Item it : res) {
                    if (!it.id.equals(base.id) && !Prefs.isHiddenTitle(it.id)) out.add(it);
                }
                main.post(() -> cb.onSimilar(out));
            } catch (Exception e) {
                AppLog.w("CoverFlow similar: " + e.getMessage());
            }
        });
    }

    interface SimilarCallback {
        void onSimilar(List<Item> list);
    }

    Bitmap poster(Item it) {
        if (it == null || it.posterUrl == null || it.posterUrl.isEmpty()) return null;
        synchronized (posters) {
            if (posters.containsKey(it.id)) return posters.get(it.id);
            if (Boolean.TRUE.equals(loadingPosters.get(it.id))) return null;
            loadingPosters.put(it.id, true);
        }
        io.execute(() -> {
            Bitmap bmp = downloadPoster(it.posterUrl);
            if (bmp != null) it.accent = extractAccent(bmp);
            synchronized (posters) {
                if (bmp != null) posters.put(it.id, bmp);
                loadingPosters.remove(it.id);
            }
            if (bmp != null) notifyListeners();
        });
        return null;
    }

    private void fetchCategory(String genre, String lang, String platform, String mediaType, double minScore, String key) {
        try {
            List<Item> out;
            if ("Marathi".equals(lang)) {
                out = fetchMarathi(minScore);
            } else {
                out = queryJustWatch(genre, lang, platform, mediaType, minScore, 40, null);
            }
            if (!out.isEmpty()) {
                memory.put(key, out);
                cache.edit()
                        .putString(key, serialize(out))
                        .putLong(key + "|at", System.currentTimeMillis())
                        .apply();
                notifyListeners();
            }
        } catch (Exception e) {
            AppLog.w("CoverFlow fetch " + key + ": " + e.getMessage());
        } finally {
            loadingCats.remove(key);
        }
    }

    private List<Item> fetchMarathi(double minScore) throws Exception {
        List<Item> out = new ArrayList<>();
        for (String title : MARATHI_TITLES) {
            List<Item> found = queryJustWatch("Top Rated", "All", "All Apps", "both", minScore, 1, title);
            if (!found.isEmpty()) out.add(found.get(0));
        }
        Collections.sort(out, (a, b) -> Double.compare(b.score, a.score));
        return out;
    }

    private List<Item> queryJustWatch(String genre, String lang, String platform, String mediaType, double minScore, int count, String search) throws Exception {
        JSONObject filter = new JSONObject();
        if (search != null && !search.isEmpty()) {
            filter.put("searchQuery", search);
        } else {
            filter.put("imdbScore", new JSONObject().put("min", minScore));
            String jwGenre = mapGenre(genre);
            if (jwGenre != null) filter.put("genres", new JSONArray().put(jwGenre));
            if ("movie".equals(mediaType)) filter.put("objectTypes", new JSONArray().put("MOVIE"));
            else if ("series".equals(mediaType)) filter.put("objectTypes", new JSONArray().put("SHOW"));

            if ("Hindi".equals(lang)) {
                filter.put("productionCountries", new JSONArray().put("IN"));
            } else if ("English".equals(lang)) {
                filter.put("productionCountries", new JSONArray().put("US").put("GB"));
            }
            String jwPkg = mapPlatformFilter(platform);
            if (jwPkg != null) filter.put("packages", new JSONArray().put(jwPkg));
        }

        JSONObject vars = new JSONObject()
                .put("country", "IN")
                .put("language", "en")
                .put("first", count)
                .put("filter", filter);
        JSONObject payload = new JSONObject()
                .put("query", JW_QUERY)
                .put("variables", vars);

        String body = post(JW_URL, payload.toString());
        JSONObject root = new JSONObject(body);
        JSONArray edges = root.getJSONObject("data").getJSONObject("popularTitles").getJSONArray("edges");
        List<Item> list = new ArrayList<>();
        for (int i = 0; i < edges.length(); i++) {
            JSONObject node = edges.getJSONObject(i).getJSONObject("node");
            JSONObject c = node.optJSONObject("content");
            if (c == null) continue;
            JSONObject scoring = c.optJSONObject("scoring");
            double imdb = scoring != null ? scoring.optDouble("imdbScore", 0) : 0;
            if (imdb <= 0) continue;

            Item it = new Item();
            it.id = node.optString("id");
            it.type = "SHOW".equals(node.optString("objectType")) ? "series" : "movie";
            it.title = c.optString("title", "");
            int yr = c.optInt("originalReleaseYear", 0);
            it.year = yr > 0 ? String.valueOf(yr) : "";
            it.score = imdb;
            it.rating = String.format(Locale.US, "%.1f", imdb);
            int tm = scoring != null && !scoring.isNull("tomatoMeter") ? scoring.optInt("tomatoMeter", -1) : -1;
            it.tomato = tm;
            int rtMin = c.optInt("runtime", 0);
            if (rtMin > 0) {
                it.runtime = rtMin >= 60 ? (rtMin / 60) + "h " + (rtMin % 60) + "m" : rtMin + "m";
            }
            it.desc = c.optString("shortDescription", "");
            String pPath = c.optString("posterUrl", "");
            if (!pPath.isEmpty()) {
                it.posterUrl = "https://images.justwatch.com" + pPath.replace("{profile}", "s592").replace("{format}", "jpg");
            }
            JSONArray gs = c.optJSONArray("genres");
            if (gs != null && gs.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int g = 0; g < gs.length() && g < 2; g++) {
                    String sn = gs.getJSONObject(g).optString("shortName");
                    String gn = reverseGenre(sn);
                    if (g == 0) it.primaryGenre = gn;
                    if (g > 0) sb.append(" · ");
                    sb.append(gn);
                }
                it.genres = sb.toString();
            } else {
                it.genres = "movie".equals(it.type) ? "Movie" : "Series";
            }

            JSONArray offers = node.optJSONArray("offers");
            if (offers != null) {
                Set<String> seenPkg = new HashSet<>();
                for (int o = 0; o < offers.length(); o++) {
                    JSONObject of = offers.getJSONObject(o);
                    JSONObject pkgObj = of.optJSONObject("package");
                    if (pkgObj == null) continue;
                    String tech = pkgObj.optString("technicalName", "");
                    String androidPkg = mapPackage(tech);
                    if (androidPkg == null || !seenPkg.add(androidPkg)) continue;
                    Offer offer = new Offer();
                    offer.appName = pkgObj.optString("clearName", tech);
                    offer.pkg = androidPkg;
                    offer.deeplink = of.optString("deeplinkURL", "");
                    offer.webUrl = of.optString("standardWebURL", "");
                    it.offers.add(offer);
                }
            }
            if (!it.title.isEmpty()) list.add(it);
        }
        return list;
    }

    private static String mapGenre(String g) {
        if (g == null) return null;
        switch (g) {
            case "Action": return "act";
            case "Sci-Fi": return "scf";
            case "Thriller": return "trl";
            case "Crime": return "crm";
            case "Comedy": return "cmy";
            case "Drama": return "drm";
            case "Mystery": return "mys";
            case "Adventure": return "adv";
            default: return null;
        }
    }

    private static String reverseGenre(String shortName) {
        if (shortName == null) return "";
        switch (shortName) {
            case "act": return "Action";
            case "scf": return "Sci-Fi";
            case "trl": return "Thriller";
            case "crm": return "Crime";
            case "cmy": return "Comedy";
            case "drm": return "Drama";
            case "mys": return "Mystery";
            case "adv": return "Adventure";
            default: return shortName.toUpperCase(Locale.US);
        }
    }

    private static String mapPlatformFilter(String p) {
        if (p == null) return null;
        switch (p) {
            case "Netflix": return "nfx";
            case "Prime Video": return "prv";
            case "JioHotstar": return "hst";
            case "Apple TV": return "atp";
            case "SonyLIV": return "slv";
            case "ZEE5": return "ze5";
            default: return null;
        }
    }

    private static String mapPackage(String tech) {
        if (tech == null) return null;
        switch (tech) {
            case "netflix": return "com.netflix.ninja";
            case "amazonprimevideo": return "com.amazon.amazonvideo.livingroom";
            case "hotstar":
            case "disneyplus": return "in.startv.hotstar";
            case "appletvplus":
            case "appletv": return "com.apple.atve.androidtv.appletv";
            case "sonyliv": return "com.sonyliv";
            case "jiocinema": return "com.jio.media.ondemand";
            case "zee5": return "com.graymatrix.did";
            case "youtube": return "com.google.android.youtube.tv";
            default: return null;
        }
    }

    private static Bitmap downloadPoster(String urlStr) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(7000);
            c.setReadTimeout(7000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; NoNonsenseTV)");
            if (c.getResponseCode() != 200) return null;
            byte[] bytes;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                bytes = out.toByteArray();
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            int sample = 1;
            while (opts.outWidth / sample > 592 || opts.outHeight / sample > 844) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            return raw != null ? roundPoster(raw) : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Resolves the direct official YouTube trailer watch URL on a background thread (NewPipe/yt-dlp style). */
    void resolveTrailerUrl(Item item, java.util.function.Consumer<String> cb) {
        String q = android.net.Uri.encode(item.title + " " + item.year + " official trailer");
        String searchUrl = "https://www.youtube.com/results?search_query=" + q;
        io.execute(() -> {
            String watchUrl = searchUrl;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(searchUrl).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
                if (c.getResponseCode() == 200) {
                    StringBuilder sb = new StringBuilder();
                    try (java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        int total = 0;
                        while ((line = br.readLine()) != null && total < 250000) {
                            int idx = line.indexOf("\"videoId\":\"");
                            if (idx >= 0 && idx + 22 <= line.length()) {
                                String vid = line.substring(idx + 11, idx + 22);
                                if (vid.matches("[A-Za-z0-9_-]{11}")) {
                                    watchUrl = "https://www.youtube.com/watch?v=" + vid;
                                    break;
                                }
                            }
                            total += line.length();
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
            String finalUrl = watchUrl;
            main.post(() -> cb.accept(finalUrl));
        });
    }

    private static Bitmap roundPoster(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setShader(new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        float r = Math.min(w, h) * 0.09f;
        c.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
        src.recycle();
        return out;
    }

    private static int extractAccent(Bitmap bmp) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int best = 0xFF2563EB;
        float bestScore = -1f;
        float[] hsv = new float[3];
        for (int gy = 1; gy <= 4; gy++) {
            int y = h * gy / 5;
            for (int gx = 1; gx <= 4; gx++) {
                int x = w * gx / 5;
                int c = bmp.getPixel(x, y);
                Color.colorToHSV(c, hsv);
                float score = hsv[1] * 2f + (hsv[2] > 0.25f && hsv[2] < 0.92f ? 0.5f : 0f);
                if (score > bestScore && hsv[1] > 0.22f && hsv[2] > 0.18f) {
                    bestScore = score;
                    best = 0xFF000000 | (c & 0xFFFFFF);
                }
            }
        }
        return best;
    }

    private static String post(String url, String jsonBody) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("User-Agent", "NoNonsenseTV/1.0");
        try (OutputStream os = c.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            c.disconnect();
        }
    }

    private static String serialize(List<Item> list) {
        JSONArray a = new JSONArray();
        for (Item it : list) {
            try {
                JSONArray ofs = new JSONArray();
                for (Offer of : it.offers) {
                    ofs.put(new JSONObject()
                            .put("appName", of.appName)
                            .put("pkg", of.pkg)
                            .put("deeplink", of.deeplink)
                            .put("webUrl", of.webUrl));
                }
                a.put(new JSONObject()
                        .put("id", it.id)
                        .put("type", it.type)
                        .put("title", it.title)
                        .put("year", it.year)
                        .put("rating", it.rating)
                        .put("score", it.score)
                        .put("tomato", it.tomato)
                        .put("runtime", it.runtime)
                        .put("genres", it.genres)
                        .put("primaryGenre", it.primaryGenre)
                        .put("desc", it.desc)
                        .put("posterUrl", it.posterUrl)
                        .put("offers", ofs));
            } catch (Exception ignored) {}
        }
        return a.toString();
    }

    private static List<Item> parseCache(String raw) {
        List<Item> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Item it = new Item();
                it.id = o.optString("id");
                it.type = o.optString("type", "movie");
                it.title = o.optString("title");
                it.year = o.optString("year");
                it.rating = o.optString("rating");
                it.score = o.optDouble("score", 0);
                it.tomato = o.optInt("tomato", -1);
                it.runtime = o.optString("runtime");
                it.genres = o.optString("genres");
                it.primaryGenre = o.optString("primaryGenre");
                it.desc = o.optString("desc");
                it.posterUrl = o.optString("posterUrl");
                JSONArray ofs = o.optJSONArray("offers");
                if (ofs != null) {
                    for (int j = 0; j < ofs.length(); j++) {
                        JSONObject oo = ofs.getJSONObject(j);
                        Offer of = new Offer();
                        of.appName = oo.optString("appName");
                        of.pkg = oo.optString("pkg");
                        of.deeplink = oo.optString("deeplink");
                        of.webUrl = oo.optString("webUrl");
                        it.offers.add(of);
                    }
                }
                out.add(it);
            }
        } catch (Exception ignored) {}
        return out;
    }
}
