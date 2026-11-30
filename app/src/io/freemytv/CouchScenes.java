package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.InputStream;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Couch Original scenic backgrounds (Night, Golden Hour, Waterline, Fog, Dawn),
 * depth-layered glass clock (peaks overlap the bottom of the digits),
 * OLED Cinema pure-black mode, and ambient weather overlays (rain, fog, snow, storm).
 */
final class CouchScenes {
    private static final String[] NAMES = {"night", "golden", "water", "fog", "dawn"};
    private static final boolean[] HAS_FG = {true, true, false, true, true};
    private static final long CYCLE_MS = 20_000L;
    private static final long FADE_MS = 1_200L;

    private final Context ctx;
    private final Runnable invalidate;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private final Bitmap[] bgs = new Bitmap[NAMES.length];
    private final Bitmap[] fgs = new Bitmap[NAMES.length];
    private final boolean[] loading = new boolean[NAMES.length];

    private int index = 0;
    private int prevIndex = -1;
    private long lastSwitchAt = SystemClock.uptimeMillis();
    private long fadeStartAt = 0;

    private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint scrimPaint = new Paint();
    private final Paint glassClock = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassDate = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint reflectPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect srcRect = new Rect();
    private final RectF dstRect = new RectF();
    private LinearGradient topScrim;
    private int scrimW, scrimH;

    // Procedural weather particles
    private static final int RAIN_COUNT = 48;
    private static final int SNOW_COUNT = 32;
    private final float[] px = new float[RAIN_COUNT];
    private final float[] py = new float[RAIN_COUNT];
    private final float[] pSpeed = new float[RAIN_COUNT];
    private final float[] pLen = new float[RAIN_COUNT];
    private boolean particlesInit = false;
    private long lastFxTick = 0;
    private long nextFlashAt = 0;
    private float flashAlpha = 0f;

    CouchScenes(Context ctx, Runnable invalidate) {
        this.ctx = ctx.getApplicationContext();
        this.invalidate = invalidate;
        glassClock.setTypeface(Ui.displaySemibold);
        glassClock.setTextAlign(Paint.Align.LEFT);
        glassDate.setTypeface(Ui.medium);
        glassDate.setTextAlign(Paint.Align.LEFT);
        reflectPaint.setTypeface(Ui.displaySemibold);
        reflectPaint.setTextAlign(Paint.Align.LEFT);
        ensureLoaded(0);
        ensureLoaded(1);
    }

    private void ensureLoaded(final int i) {
        if (i < 0 || i >= NAMES.length || bgs[i] != null || loading[i]) return;
        loading[i] = true;
        loader.execute(() -> {
            Bitmap bg = loadAsset("scenes/scene-" + NAMES[i] + ".jpg");
            Bitmap fg = HAS_FG[i] ? loadAsset("scenes/scene-" + NAMES[i] + "-fg.webp") : null;
            main.post(() -> {
                bgs[i] = bg;
                fgs[i] = fg;
                loading[i] = false;
                invalidate.run();
            });
        });
    }

    private Bitmap loadAsset(String path) {
        try (InputStream in = ctx.getAssets().open(path)) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeStream(in, null, opts);
        } catch (Exception e) {
            AppLog.w("CouchScenes load " + path + ": " + e.getMessage());
            return null;
        }
    }

    /** Advances scene cycling and returns true if an animation frame is active. */
    boolean tick(long up) {
        if (Prefs.oled() || !Prefs.scenes()) return false;
        if (up - lastSwitchAt >= CYCLE_MS) {
            prevIndex = index;
            index = (index + 1) % NAMES.length;
            lastSwitchAt = up;
            fadeStartAt = up;
            ensureLoaded(index);
            ensureLoaded((index + 1) % NAMES.length);
        }
        if (fadeStartAt != 0 && up - fadeStartAt >= FADE_MS) {
            fadeStartAt = 0;
            prevIndex = -1;
        }
        return fadeStartAt != 0;
    }

    boolean isWeatherFxActive(int wxCode) {
        if (!Prefs.weatherFx() || Prefs.oled()) return false;
        return isRain(wxCode) || isStorm(wxCode) || isFog(wxCode) || isSnow(wxCode);
    }

    void draw(Canvas c, int w, int h, float k, long up, String clockText, String dateText,
              int wxCode, float drawerProgress) {
        if (Prefs.oled()) {
            c.drawColor(0xFF000000);
            drawClockText(c, w, h, k, clockText, dateText, 0xFFF2F2F7, 0x99FFFFFF, false);
            return;
        }

        ensureLoaded(index);
        float fade = fadeStartAt == 0 ? 1f : Math.min(1f, (up - fadeStartAt) / (float) FADE_MS);
        // Smoothstep
        fade = fade * fade * (3f - 2f * fade);

        // 1. Background image(s)
        c.drawColor(0xFF0A0D14);
        if (prevIndex >= 0 && bgs[prevIndex] != null && fade < 1f) {
            drawCover(c, bgs[prevIndex], w, h, 255);
        }
        if (bgs[index] != null) {
            drawCover(c, bgs[index], w, h, Math.round(255 * fade));
        }

        // Subtle dark gradient at top-right & bottom for readability of Market/Weather cards & app dock
        if (topScrim == null || scrimW != w || scrimH != h) {
            scrimW = w;
            scrimH = h;
            topScrim = new LinearGradient(0, 0, 0, h,
                    new int[]{0x44000000, 0x10000000, 0x20000000, 0x88000000},
                    new float[]{0f, 0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP);
        }
        scrimPaint.setShader(topScrim);
        c.drawRect(0, 0, w, h, scrimPaint);

        // 2. Ambient Weather Effects (behind the foreground peaks)
        if (Prefs.weatherFx()) {
            drawWeatherFx(c, w, h, k, up, wxCode);
        }

        // 3. Depth-layered Glass Clock (drawn BEFORE foreground mountain cutout!)
        boolean isWater = !HAS_FG[index];
        drawClockText(c, w, h, k, clockText, dateText, 0xDCFFFFFF, 0xCCFFFFFF, isWater);

        // 4. Foreground mountain/horizon cutout (overlaps the bottom of the clock)
        if (prevIndex >= 0 && fgs[prevIndex] != null && fade < 1f) {
            drawCover(c, fgs[prevIndex], w, h, Math.round(255 * (1f - fade)));
        }
        if (fgs[index] != null) {
            drawCover(c, fgs[index], w, h, Math.round(255 * fade));
        }

        // 5. Drawer veil when open
        if (drawerProgress > 0.01f) {
            scrimPaint.setShader(null);
            scrimPaint.setColor(Ui.alpha(0xFF000000, 0.52f * Math.min(1f, drawerProgress)));
            c.drawRect(0, 0, w, h, scrimPaint);
        }
    }

    private void drawClockText(Canvas c, int w, int h, float k, String clockText, String dateText,
                               int clockColor, int dateColor, boolean waterReflect) {
        if (clockText == null || clockText.isEmpty()) return;
        float x = 80 * k;
        // Position clock in the sky/horizon zone so mountain peaks overlap its lower portion
        float clockSize = 180 * k;
        float dateSize = 32 * k;
        float dateY = 152 * k;
        float clockY = 326 * k;

        glassDate.setTextSize(dateSize);
        glassDate.setColor(dateColor);
        glassDate.setShadowLayer(10 * k, 0, 2 * k, 0x66000000);
        if (dateText != null && !dateText.isEmpty()) {
            c.drawText(dateText, x - Ui.leftBearing(glassDate, dateText), dateY, glassDate);
        }

        glassClock.setTextSize(clockSize);
        glassClock.setColor(clockColor);
        glassClock.setShadowLayer(24 * k, 0, 6 * k, 0x55000000);
        float cx = x - Ui.leftBearing(glassClock, clockText);
        c.drawText(clockText, cx, clockY, glassClock);

        if (waterReflect) {
            c.save();
            c.scale(1f, -0.35f, cx, clockY + 14 * k);
            reflectPaint.setTextSize(clockSize);
            reflectPaint.setColor(0x28FFFFFF);
            c.drawText(clockText, cx, clockY + 14 * k, reflectPaint);
            c.restore();
        }
    }

    private void drawCover(Canvas c, Bitmap bmp, int w, int h, int alpha) {
        if (bmp == null || alpha <= 1) return;
        int bw = bmp.getWidth();
        int bh = bmp.getHeight();
        float scale = Math.max(w / (float) bw, h / (float) bh);
        float sw = w / scale;
        float sh = h / scale;
        int left = Math.round((bw - sw) / 2f);
        int top = Math.round((bh - sh) / 2f);
        srcRect.set(left, top, Math.round(left + sw), Math.round(top + sh));
        dstRect.set(0, 0, w, h);
        imgPaint.setAlpha(alpha);
        c.drawBitmap(bmp, srcRect, dstRect, imgPaint);
    }

    private void initParticles(int w, int h) {
        Random r = new Random(42);
        for (int i = 0; i < RAIN_COUNT; i++) {
            px[i] = r.nextFloat() * w;
            py[i] = r.nextFloat() * h;
            pSpeed[i] = 550f + r.nextFloat() * 450f;
            pLen[i] = 16f + r.nextFloat() * 22f;
        }
        particlesInit = true;
    }

    private void drawWeatherFx(Canvas c, int w, int h, float k, long up, int code) {
        if (!particlesInit) initParticles(w, h);
        float dt = lastFxTick == 0 ? 0.016f : Math.min(0.05f, (up - lastFxTick) / 1000f);
        lastFxTick = up;

        boolean rain = isRain(code) || isStorm(code);
        boolean snow = isSnow(code);
        boolean fog = isFog(code);

        if (rain) {
            fxPaint.setStyle(Paint.Style.STROKE);
            fxPaint.setStrokeWidth(1.5f * k);
            fxPaint.setColor(0x45DCE8FF);
            for (int i = 0; i < RAIN_COUNT; i++) {
                py[i] += pSpeed[i] * k * dt;
                px[i] += pSpeed[i] * 0.12f * k * dt;
                if (py[i] > h) {
                    py[i] = -pLen[i] * k;
                    px[i] = (px[i] + w * 0.37f) % w;
                }
                if (px[i] > w) px[i] -= w;
                c.drawLine(px[i], py[i], px[i] + pLen[i] * 0.12f * k, py[i] + pLen[i] * k, fxPaint);
            }
            if (isStorm(code)) {
                if (nextFlashAt == 0) nextFlashAt = up + 5000;
                if (up >= nextFlashAt) {
                    flashAlpha = 0.22f;
                    nextFlashAt = up + 6000 + (up % 5000);
                }
                if (flashAlpha > 0.005f) {
                    fxPaint.setStyle(Paint.Style.FILL);
                    fxPaint.setColor(Ui.alpha(0xFFE8F0FF, flashAlpha));
                    c.drawRect(0, 0, w, h, fxPaint);
                    flashAlpha *= 0.85f;
                }
            }
        } else if (snow) {
            fxPaint.setStyle(Paint.Style.FILL);
            fxPaint.setColor(0x66FFFFFF);
            for (int i = 0; i < SNOW_COUNT; i++) {
                py[i] += (pSpeed[i] * 0.14f) * k * dt;
                px[i] += (float) Math.sin(up / 900.0 + i) * 24f * k * dt;
                if (py[i] > h) py[i] = -10f;
                if (px[i] < 0) px[i] += w;
                if (px[i] > w) px[i] -= w;
                c.drawCircle(px[i], py[i], (2.2f + (i % 3)) * k, fxPaint);
            }
        } else if (fog) {
            fxPaint.setStyle(Paint.Style.FILL);
            float drift = (float) Math.sin(up / 4500.0) * 60f * k;
            fxPaint.setColor(0x1EFFFFFF);
            c.drawRect(0, h * 0.42f + drift * 0.2f, w, h * 0.72f, fxPaint);
            fxPaint.setColor(0x16FFFFFF);
            c.drawRect(0, h * 0.58f - drift * 0.15f, w, h, fxPaint);
        }
    }

    private static boolean isRain(int c) {
        return (c >= 51 && c <= 67) || (c >= 80 && c <= 82);
    }

    private static boolean isSnow(int c) {
        return (c >= 71 && c <= 77) || c == 85 || c == 86;
    }

    private static boolean isFog(int c) {
        return c == 45 || c == 48;
    }

    private static boolean isStorm(int c) {
        return c >= 95 && c <= 99;
    }
}
