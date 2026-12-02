package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fetches IMDb-rated Movies and Series by category/genre from Cinemeta (zero API key required),
 * caches JSON + scaled poster bitmaps, and extracts each poster's accent color for ambient light.
 */
final class CoverFlowCatalog {
    static final class Item {
        String id;
        String type;      // "movie" or "series"
        String title;
        String year;
        String rating;
        double score;
        String genres;
        String desc;
        String posterUrl;
        int accent = 0xFF2563EB;
    }

    static final String[] ALL_GENRES = {
        "Top Rated", "Action", "Sci-Fi", "Thriller", "Crime", "Comedy", "Drama", "Mystery", "Adventure"
    };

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
        cache = c.getSharedPreferences("coverflow_cache", Context.MODE_PRIVATE);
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

    /** Returns cached items immediately (or triggers background fetch). mediaType: "both", "movie", "series". */
    List<Item> items(String genre, String mediaType, double minScore) {
        String key = genre + "|" + mediaType;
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
            io.execute(() -> fetchCategory(genre, mediaType, key));
        }
        if (raw == null) return Collections.emptyList();
        List<Item> filtered = new ArrayList<>();
        for (Item it : raw) {
            if (it.score >= minScore) filtered.add(it);
        }
        return filtered;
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
            if (bmp != null) {
                it.accent = extractAccent(bmp);
            }
            synchronized (posters) {
                if (bmp != null) posters.put(it.id, bmp);
                loadingPosters.remove(it.id);
            }
            if (bmp != null) notifyListeners();
        });
        return null;
    }

    private void fetchCategory(String genre, String mediaType, String key) {
        try {
            List<Item> out = new ArrayList<>();
            if ("both".equals(mediaType) || "movie".equals(mediaType)) {
                out.addAll(fetchFeed("movie", genre));
            }
            if ("both".equals(mediaType) || "series".equals(mediaType)) {
                out.addAll(fetchFeed("series", genre));
            }
            Collections.sort(out, (a, b) -> Double.compare(b.score, a.score));
            if (out.size() > 30) out = new ArrayList<>(out.subList(0, 30));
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

    private List<Item> fetchFeed(String type, String genre) throws Exception {
        String url;
        if (genre == null || genre.isEmpty() || "Top Rated".equalsIgnoreCase(genre)) {
            url = "https://v3-cinemeta.strem.io/catalog/" + type + "/top.json";
        } else {
            url = "https://v3-cinemeta.strem.io/catalog/" + type + "/top/genre=" + URLEncoder.encode(genre, "UTF-8") + ".json";
        }
        String body = get(url);
        JSONObject root = new JSONObject(body);
        JSONArray metas = root.optJSONArray("metas");
        List<Item> list = new ArrayList<>();
        if (metas == null) return list;
        for (int i = 0; i < metas.length() && list.size() < 25; i++) {
            JSONObject m = metas.optJSONObject(i);
            if (m == null) continue;
            String rStr = m.optString("imdbRating", "");
            double score = 0;
            try {
                if (!rStr.isEmpty()) score = Double.parseDouble(rStr);
            } catch (Exception ignored) {}
            if (score <= 0) continue;
            Item it = new Item();
            it.id = m.optString("id", m.optString("imdb_id", ""));
            it.type = type;
            it.title = m.optString("name", "");
            it.year = m.optString("releaseInfo", "");
            if (it.year.length() > 4) it.year = it.year.substring(0, 4);
            it.rating = String.format(java.util.Locale.US, "%.1f", score);
            it.score = score;
            it.desc = m.optString("description", "");
            it.posterUrl = m.optString("poster", "");
            JSONArray gs = m.optJSONArray("genres");
            if (gs != null && gs.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int g = 0; g < gs.length() && g < 2; g++) {
                    if (g > 0) sb.append(" · ");
                    sb.append(gs.optString(g));
                }
                it.genres = sb.toString();
            } else {
                it.genres = "movie".equals(type) ? "Movie" : "Series";
            }
            if (!it.title.isEmpty()) list.add(it);
        }
        return list;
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
            while (opts.outWidth / sample > 360 || opts.outHeight / sample > 540) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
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

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; NoNonsenseTV)");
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
                a.put(new JSONObject()
                        .put("id", it.id)
                        .put("type", it.type)
                        .put("title", it.title)
                        .put("year", it.year)
                        .put("rating", it.rating)
                        .put("score", it.score)
                        .put("genres", it.genres)
                        .put("desc", it.desc)
                        .put("posterUrl", it.posterUrl));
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
                it.genres = o.optString("genres");
                it.desc = o.optString("desc");
                it.posterUrl = o.optString("posterUrl");
                out.add(it);
            }
        } catch (Exception ignored) {}
        return out;
    }
}
