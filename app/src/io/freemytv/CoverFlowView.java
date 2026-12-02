package io.freemytv;

import android.app.Activity;
import android.app.SearchManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Camera;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.List;

/**
 * iPod-style 3D Cover Flow for "Worth Watching" recommendations (Cinemeta IMDb catalog),
 * with configurable genre pills, Movies/Series/Both toggle, and "Where to Watch" app launcher.
 */
final class CoverFlowView implements CoverFlowCatalog.Listener {
    private static final int FOCUS_CATS = 0, FOCUS_MEDIA = 1, FOCUS_FLOW = 2, FOCUS_WATCH = 3;
    private static final String[][] STREAM_APPS = {
        {"Netflix", "com.netflix.ninja"},
        {"Prime Video", "com.amazon.amazonvideo.livingroom"},
        {"JioHotstar", "in.startv.hotstar"},
        {"Apple TV", "com.apple.atve.androidtv.appletv"},
        {"YouTube", "com.google.android.youtube.tv"}
    };

    private final Activity activity;
    private final CoverFlowCatalog catalog;
    private final Runnable invalidate;
    private final Click click;

    private boolean open = false;
    private int focusZone = FOCUS_FLOW;
    private int catIndex = 0;
    private int flowIndex = 0;
    private int watchIndex = 0;
    private float smoothPos = 0f;
    private int ambientColor = 0xFF2563EB;

    private List<String> genres = new ArrayList<>();
    private List<CoverFlowCatalog.Item> items = new ArrayList<>();
    private final List<String[]> watchApps = new ArrayList<>();

    private final Camera camera = new Camera();
    private final Matrix matrix = new Matrix();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint reflectPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint pillPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint subPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path clip = new Path();

    CoverFlowView(Activity activity, Click click, Runnable invalidate) {
        this.activity = activity;
        this.click = click;
        this.invalidate = invalidate;
        this.catalog = CoverFlowCatalog.get(activity);
        this.catalog.addListener(this);

        border.setStyle(Paint.Style.STROKE);
        pillPaint.setTypeface(Ui.medium);
        titlePaint.setTypeface(Ui.displaySemibold);
        subPaint.setTypeface(Ui.regular);
        badgePaint.setTypeface(Ui.semibold);
    }

    boolean isOpen() {
        return open;
    }

    void open() {
        open = true;
        focusZone = FOCUS_FLOW;
        reload();
        refreshWatchApps();
        invalidate.run();
    }

    void close() {
        open = false;
        invalidate.run();
    }

    void reload() {
        genres = Prefs.activeGenres();
        if (catIndex >= genres.size()) catIndex = 0;
        String g = genres.get(catIndex);
        items = catalog.items(g, Prefs.mediaType(), Prefs.minRating());
        if (flowIndex >= items.size()) flowIndex = Math.max(0, items.size() - 1);
        smoothPos = flowIndex;
        invalidate.run();
    }

    private void refreshWatchApps() {
        watchApps.clear();
        PackageManager pm = activity.getPackageManager();
        for (String[] app : STREAM_APPS) {
            if (HomeApps.launchIntent(pm, app[1]) != null) {
                watchApps.add(app);
            }
        }
        if (watchApps.isEmpty()) {
            watchApps.add(new String[]{"YouTube", "com.google.android.youtube.tv"});
        }
    }

    @Override
    public void onCatalogUpdated() {
        if (!open) return;
        String g = genres.isEmpty() ? "Top Rated" : genres.get(catIndex);
        items = catalog.items(g, Prefs.mediaType(), Prefs.minRating());
        if (flowIndex >= items.size()) flowIndex = Math.max(0, items.size() - 1);
        invalidate.run();
    }

    boolean step(float dt) {
        if (!open) return false;
        boolean moving = false;
        float diff = flowIndex - smoothPos;
        if (Math.abs(diff) > 0.005f) {
            smoothPos += diff * Math.min(1f, dt * 11f);
            moving = true;
        } else {
            smoothPos = flowIndex;
        }
        int targetColor = (!items.isEmpty() && flowIndex < items.size()) ? items.get(flowIndex).accent : 0xFF2563EB;
        if (ambientColor != targetColor) {
            ambientColor = mixColor(ambientColor, targetColor, Math.min(1f, dt * 7f));
            moving = true;
        }
        return moving;
    }

    /** Handles D-Pad keys while Cover Flow is open. Returns false only if user pressed Back/Up to close. */
    boolean onKeyDown(int keyCode, Runnable openDrawerFallback) {
        if (!open) return false;

        if (focusZone == FOCUS_WATCH) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_BACK:
                    click.move();
                    focusZone = FOCUS_FLOW;
                    invalidate.run();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (watchIndex > 0) { watchIndex--; click.move(); invalidate.run(); }
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (watchIndex + 1 < watchApps.size()) { watchIndex++; click.move(); invalidate.run(); }
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    launchWatchApp();
                    return true;
                default:
                    return true;
            }
        }

        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
                click.move();
                close();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                click.move();
                if (focusZone == FOCUS_FLOW) {
                    focusZone = FOCUS_CATS;
                } else {
                    close();
                }
                invalidate.run();
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                click.move();
                if (focusZone == FOCUS_CATS || focusZone == FOCUS_MEDIA) {
                    focusZone = FOCUS_FLOW;
                    invalidate.run();
                } else {
                    // Down from Cover Flow opens Inputs / Audio / Settings drawer
                    close();
                    if (openDrawerFallback != null) openDrawerFallback.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (focusZone == FOCUS_FLOW && flowIndex > 0) {
                    flowIndex--;
                    click.move();
                    invalidate.run();
                } else if (focusZone == FOCUS_CATS && catIndex > 0) {
                    catIndex--;
                    flowIndex = 0;
                    click.move();
                    reload();
                } else if (focusZone == FOCUS_MEDIA) {
                    focusZone = FOCUS_CATS;
                    catIndex = Math.max(0, genres.size() - 1);
                    click.move();
                    reload();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (focusZone == FOCUS_FLOW && flowIndex + 1 < items.size()) {
                    flowIndex++;
                    click.move();
                    invalidate.run();
                } else if (focusZone == FOCUS_CATS) {
                    if (catIndex + 1 < genres.size()) {
                        catIndex++;
                        flowIndex = 0;
                        click.move();
                        reload();
                    } else {
                        focusZone = FOCUS_MEDIA;
                        click.move();
                        invalidate.run();
                    }
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (focusZone == FOCUS_MEDIA) {
                    cycleMediaType();
                    click.open();
                } else if (focusZone == FOCUS_FLOW && !items.isEmpty()) {
                    watchIndex = 0;
                    focusZone = FOCUS_WATCH;
                    click.open();
                    invalidate.run();
                }
                return true;
            default:
                return true;
        }
    }

    private void cycleMediaType() {
        String cur = Prefs.mediaType();
        String next = "both".equals(cur) ? "movie" : "movie".equals(cur) ? "series" : "both";
        Prefs.setMediaType(next);
        flowIndex = 0;
        reload();
    }

    private void launchWatchApp() {
        if (items.isEmpty() || watchApps.isEmpty()) return;
        CoverFlowCatalog.Item item = items.get(flowIndex);
        String[] app = watchApps.get(watchIndex);
        String pkg = app[1];
        click.open();
        focusZone = FOCUS_FLOW;

        try {
            if ("com.google.android.youtube.tv".equals(pkg)) {
                Intent yt = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(item.title + " trailer")));
                yt.setPackage(pkg);
                yt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(yt);
                return;
            }
            Intent search = new Intent(Intent.ACTION_SEARCH);
            search.setPackage(pkg);
            search.putExtra(SearchManager.QUERY, item.title);
            search.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (activity.getPackageManager().resolveActivity(search, 0) != null) {
                activity.startActivity(search);
                return;
            }
        } catch (Exception ignored) {}

        Intent launch = HomeApps.launchIntent(activity.getPackageManager(), pkg);
        if (launch != null) {
            try {
                activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {}
        }
    }

    void draw(Canvas c, int w, int h, float k) {
        if (!open) return;

        // 1. Deep backdrop + Dynamic Ambient Light synced to focused poster
        c.drawColor(0xFF060912);
        RadialGradient glow = new RadialGradient(
                w * 0.5f, h * 0.52f, w * 0.58f,
                new int[]{Ui.alpha(ambientColor, 0.42f), Ui.alpha(ambientColor, 0.12f), 0x00000000},
                new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
        fill.setShader(glow);
        c.drawRect(0, 0, w, h, fill);
        fill.setShader(null);

        // 2. Top Row: Category Pills + Movies/Series/Both Toggle
        drawTopBar(c, w, k);

        // 3. Center Stage: iPod 3D Cover Flow Posters
        if (items.isEmpty()) {
            titlePaint.setTextSize(32 * k);
            titlePaint.setColor(0xCCFFFFFF);
            titlePaint.setTextAlign(Paint.Align.CENTER);
            c.drawText("Loading top-rated shows…", w * 0.5f, h * 0.48f, titlePaint);
            titlePaint.setTextAlign(Paint.Align.LEFT);
        } else {
            drawCoverFlow(c, w, h, k);
            drawFooterInfo(c, w, h, k);
        }

        // 4. Optional "Where to Watch" modal overlay
        if (focusZone == FOCUS_WATCH && !items.isEmpty()) {
            drawWatchModal(c, w, h, k);
        }
    }

    private void drawTopBar(Canvas c, int w, float k) {
        float y = 62 * k;
        float x = 80 * k;
        pillPaint.setTextSize(21 * k);
        pillPaint.setTextAlign(Paint.Align.CENTER);

        subPaint.setTextSize(18 * k);
        subPaint.setColor(0x88FFFFFF);
        c.drawText("WORTH WATCHING", x, y - 34 * k, subPaint);

        for (int i = 0; i < genres.size(); i++) {
            String g = genres.get(i);
            float tw = pillPaint.measureText(g);
            float pw = tw + 34 * k, ph = 42 * k;
            rect.set(x, y, x + pw, y + ph);
            boolean sel = (i == catIndex);
            boolean foc = (focusZone == FOCUS_CATS && sel);
            fill.setColor(foc ? 0xFFFFFFFF : sel ? 0x44FFFFFF : 0x1AFFFFFF);
            c.drawRoundRect(rect, ph / 2, ph / 2, fill);
            pillPaint.setColor(foc ? 0xFF111113 : 0xF0FFFFFF);
            c.drawText(g, rect.centerX(), rect.centerY() + Ui.halfCap(pillPaint), pillPaint);
            x += pw + 12 * k;
        }

        // Movies / Series / Both Toggle Pill on Top Right
        String mt = Prefs.mediaType();
        String mediaLabel = "movie".equals(mt) ? "Movies" : "series".equals(mt) ? "Series" : "Movies & Series";
        float mw = pillPaint.measureText(mediaLabel) + 38 * k, mh = 42 * k;
        float right = w - 80 * k;
        rect.set(right - mw, y, right, y + mh);
        boolean mFoc = (focusZone == FOCUS_MEDIA);
        fill.setColor(mFoc ? 0xFFFFFFFF : 0x26FFFFFF);
        c.drawRoundRect(rect, mh / 2, mh / 2, fill);
        pillPaint.setColor(mFoc ? 0xFF111113 : 0xF0FFFFFF);
        c.drawText(mediaLabel, rect.centerX(), rect.centerY() + Ui.halfCap(pillPaint), pillPaint);
    }

    private void drawCoverFlow(Canvas c, int w, int h, float k) {
        float cx = w * 0.5f;
        float cy = h * 0.45f;
        float cardW = 248 * k;
        float cardH = 364 * k;
        float radius = 18 * k;

        int centerIdx = Math.round(smoothPos);
        // Draw outer cards first, center card last so it sits on top
        for (int step = 3; step >= 0; step--) {
            if (step == 0) {
                drawCard(c, centerIdx, cx, cy, cardW, cardH, radius, k);
            } else {
                drawCard(c, centerIdx - step, cx, cy, cardW, cardH, radius, k);
                drawCard(c, centerIdx + step, cx, cy, cardW, cardH, radius, k);
            }
        }
    }

    private void drawCard(Canvas c, int idx, float cx, float cy, float cardW, float cardH, float radius, float k) {
        if (idx < 0 || idx >= items.size()) return;
        float d = idx - smoothPos;
        float abs = Math.abs(d);
        if (abs > 3.2f) return;

        CoverFlowCatalog.Item item = items.get(idx);
        Bitmap bmp = catalog.poster(item);

        // Cover Flow geometry: center pops forward, sides tilt inward ±42 deg
        float tx = d == 0 ? 0 : Math.signum(d) * (250 * k + (abs - 1f) * 155 * k);
        if (abs < 1f) tx = d * 250 * k;
        float rotY = d == 0 ? 0 : (d > 0 ? -42f * Math.min(1f, abs) : 42f * Math.min(1f, abs));
        float scale = 1.08f - Math.min(1f, abs) * 0.20f - Math.max(0f, abs - 1f) * 0.08f;
        float alpha = Math.max(0.25f, 1f - abs * 0.24f);

        c.save();
        camera.save();
        camera.setLocation(0, 0, -18 * k);
        camera.rotateY(rotY);
        camera.getMatrix(matrix);
        camera.restore();

        matrix.preTranslate(-cardW / 2f, -cardH / 2f);
        matrix.postScale(scale, scale);
        matrix.postTranslate(cx + tx, cy);
        c.concat(matrix);

        rect.set(0, 0, cardW, cardH);

        // Subtle iPod mirror reflection below the poster
        if (bmp != null) {
            c.save();
            c.translate(0, cardH + 12 * k);
            c.scale(1f, -0.32f, cardW / 2f, 0);
            reflectPaint.setAlpha(Math.round(55 * alpha));
            c.drawBitmap(bmp, null, rect, reflectPaint);
            c.restore();
        }

        // Clip rounded poster
        c.save();
        clip.reset();
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW);
        c.clipPath(clip);

        if (bmp != null) {
            imgPaint.setAlpha(Math.round(255 * alpha));
            c.drawBitmap(bmp, null, rect, imgPaint);
        } else {
            fill.setColor(Ui.alpha(item.accent, alpha));
            c.drawRect(rect, fill);
            titlePaint.setTextSize(24 * k);
            titlePaint.setColor(Ui.alpha(0xFFFFFFFF, alpha));
            c.drawText(TextUtils.ellipsize(item.title, titlePaint, cardW - 28 * k, TextUtils.TruncateAt.END).toString(),
                    14 * k, cardH * 0.5f, titlePaint);
        }

        // IMDb rating pill in top-left corner of poster
        badgePaint.setTextSize(17 * k);
        badgePaint.setTextAlign(Paint.Align.CENTER);
        String rText = "★ " + item.rating;
        float rw = badgePaint.measureText(rText) + 20 * k;
        RectF br = new RectF(12 * k, 12 * k, 12 * k + rw, 38 * k);
        fill.setColor(Ui.alpha(0xFF000000, 0.72f * alpha));
        c.drawRoundRect(br, 13 * k, 13 * k, fill);
        badgePaint.setColor(Ui.alpha(0xFFFBBF24, alpha));
        c.drawText(rText, br.centerX(), br.centerY() + Ui.halfCap(badgePaint), badgePaint);
        c.restore();

        // Crisp border on focused center card
        if (abs < 0.35f && focusZone == FOCUS_FLOW) {
            border.setStrokeWidth(3.5f * k);
            border.setColor(0xEEFFFFFF);
            c.drawRoundRect(rect, radius, radius, border);
        } else {
            border.setStrokeWidth(1.5f * k);
            border.setColor(Ui.alpha(0xFFFFFFFF, 0.20f * alpha));
            c.drawRoundRect(rect, radius, radius, border);
        }

        c.restore();
    }

    private void drawFooterInfo(Canvas c, int w, int h, float k) {
        if (items.isEmpty()) return;
        CoverFlowCatalog.Item cur = items.get(flowIndex);
        float left = 80 * k;
        float bottom = h - 56 * k;

        // Rating + Year + Genre pill line
        badgePaint.setTextSize(19 * k);
        badgePaint.setTextAlign(Paint.Align.CENTER);
        String scoreTag = "★ " + cur.rating + " IMDb";
        float bw = badgePaint.measureText(scoreTag) + 24 * k;
        rect.set(left, bottom - 118 * k, left + bw, bottom - 86 * k);
        fill.setColor(0x33FBBF24);
        c.drawRoundRect(rect, 16 * k, 16 * k, fill);
        badgePaint.setColor(0xFFFBBF24);
        c.drawText(scoreTag, rect.centerX(), rect.centerY() + Ui.halfCap(badgePaint), badgePaint);

        subPaint.setTextSize(22 * k);
        subPaint.setColor(0xAAFFFFFF);
        String meta = cur.year + (cur.genres.isEmpty() ? "" : "  ·  " + cur.genres) + "  ·  " + ("series".equals(cur.type) ? "Series" : "Movie");
        c.drawText(meta, rect.right + 18 * k, rect.centerY() + Ui.halfCap(subPaint), subPaint);

        // Title
        titlePaint.setTextSize(42 * k);
        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(TextUtils.ellipsize(cur.title, titlePaint, w * 0.62f, TextUtils.TruncateAt.END).toString(),
                left, bottom - 40 * k, titlePaint);

        // Description
        subPaint.setTextSize(21 * k);
        subPaint.setColor(0x99FFFFFF);
        String desc = cur.desc == null ? "" : cur.desc;
        c.drawText(TextUtils.ellipsize(desc, subPaint, w * 0.62f, TextUtils.TruncateAt.END).toString(),
                left, bottom - 4 * k, subPaint);

        // Right-side action hints
        pillPaint.setTextSize(20 * k);
        pillPaint.setTextAlign(Paint.Align.CENTER);
        String okHint = "OK: Where to Watch";
        float hw = pillPaint.measureText(okHint) + 34 * k, hh = 44 * k;
        rect.set(w - 80 * k - hw, bottom - 70 * k, w - 80 * k, bottom - 26 * k);
        fill.setColor(0xFFFFFFFF);
        c.drawRoundRect(rect, hh / 2, hh / 2, fill);
        pillPaint.setColor(0xFF111113);
        c.drawText(okHint, rect.centerX(), rect.centerY() + Ui.halfCap(pillPaint), pillPaint);

        subPaint.setTextSize(17 * k);
        subPaint.setColor(0x80FFFFFF);
        subPaint.setTextAlign(Paint.Align.RIGHT);
        c.drawText("↑ Categories / Home   ·   ↓ Inputs & Audio", w - 80 * k, bottom, subPaint);
        subPaint.setTextAlign(Paint.Align.LEFT);
    }

    private void drawWatchModal(Canvas c, int w, int h, float k) {
        fill.setColor(0xB8000000);
        c.drawRect(0, 0, w, h, fill);

        CoverFlowCatalog.Item cur = items.get(flowIndex);
        float mw = 600 * k;
        float rowH = 64 * k;
        float mh = 136 * k + watchApps.size() * (rowH + 10 * k);
        float left = (w - mw) / 2f, top = (h - mh) / 2f;

        rect.set(left, top, left + mw, top + mh);
        fill.setColor(0xF0181A22);
        c.drawRoundRect(rect, 24 * k, 24 * k, fill);
        border.setStrokeWidth(1.5f * k);
        border.setColor(0x33FFFFFF);
        c.drawRoundRect(rect, 24 * k, 24 * k, border);

        titlePaint.setTextSize(28 * k);
        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Watch \"" + TextUtils.ellipsize(cur.title, titlePaint, mw - 160 * k, TextUtils.TruncateAt.END) + "\"",
                left + 32 * k, top + 56 * k, titlePaint);

        subPaint.setTextSize(18 * k);
        subPaint.setColor(0x88FFFFFF);
        c.drawText("Choose an app on your TV", left + 32 * k, top + 88 * k, subPaint);

        pillPaint.setTextSize(22 * k);
        pillPaint.setTextAlign(Paint.Align.LEFT);
        float ry = top + 114 * k;
        for (int i = 0; i < watchApps.size(); i++) {
            boolean sel = (i == watchIndex);
            rect.set(left + 28 * k, ry, left + mw - 28 * k, ry + rowH);
            fill.setColor(sel ? 0xFFFFFFFF : 0x1AFFFFFF);
            c.drawRoundRect(rect, 14 * k, 14 * k, fill);
            pillPaint.setColor(sel ? 0xFF111113 : 0xF0FFFFFF);
            c.drawText("Search in " + watchApps.get(i)[0], rect.left + 24 * k, rect.centerY() + Ui.halfCap(pillPaint), pillPaint);
            ry += rowH + 10 * k;
        }
    }

    private static int mixColor(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 255) * (1 - f) + ((b >> 16) & 255) * f);
        int g = Math.round(((a >> 8) & 255) * (1 - f) + ((b >> 8) & 255) * f);
        int bl = Math.round((a & 255) * (1 - f) + (b & 255) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
}
