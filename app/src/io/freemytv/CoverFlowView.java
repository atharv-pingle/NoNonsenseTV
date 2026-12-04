package io.freemytv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Camera;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Renders the "Worth Watching" recommendations both as:
 * 1) an in-launcher horizontal row inside the Down drawer (default), and
 * 2) an optional full-screen iPod 3D Cover Flow (opened via the "Full View" button).
 */
final class CoverFlowView implements CoverFlowCatalog.Listener {
    // Zones inside Full View
    private static final int FULL_CONTROLS = 0, FULL_FLOW = 1;
    // Sub-zones inside Launcher Row
    private static final int ROW_CONTROLS = 0, ROW_CARDS = 1;

    private static final class ActionItem {
        String label;
        int kind; // 0=offer, 1=fallbackSearch, 2=trailer, 3=similar, 4=hide
        CoverFlowCatalog.Offer offer;
        String pkg;
        String fallbackUrl;
    }

    private final Activity activity;
    private final CoverFlowCatalog catalog;
    private final Runnable invalidate;
    private final Click click;
    private final Random rng = new Random();

    // Selector modal modes (Netflix-style)
    private static final int SEL_NONE = 0, SEL_GENRE = 1, SEL_LANG = 2, SEL_PLATFORM = 3;

    private boolean fullOpen = false;
    private boolean actionOpen = false;
    private boolean rowFocused = false;
    private int selectorMode = SEL_NONE;
    private int selectorIndex = 0;
    private int rowSubZone = ROW_CARDS;
    private int fullSubZone = FULL_FLOW;
    private int controlIndex = 0; // 0=Genre, 1=Lang, 2=Platform, 3=Type, 4=Search, 5=Random, 6=FullView
    private int genreIndex = 0;
    private int langIndex = 0;
    private int platformIndex = 0;
    private int itemIndex = 0;
    private int actionIndex = 0;

    private float smoothPos = 0f;
    private float rowScroll = 0f;
    private float targetRowScroll = 0f;
    private float shuffleTimer = 0f;
    private float shufflePop = 0f;
    private float shuffleStepAccum = 0f;
    private int shuffleDisplayIdx = 0;
    private int shuffleTarget = 0;
    private int ambientColor = 0xFF2563EB;
    private boolean similarMode = false;
    private String similarTitle = "";
    private boolean searchMode = false;
    private String searchQuery = "";

    private List<String> genres = new ArrayList<>();
    private List<CoverFlowCatalog.Item> items = new ArrayList<>();
    private final List<ActionItem> actions = new ArrayList<>();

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
    private final RectF badgeRect = new RectF();
    private final Path clip = new Path();
    private RadialGradient cachedGlow = null;
    private int cachedGlowColor = 0;
    private int cachedGlowW = 0, cachedGlowH = 0;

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

        String savedLang = Prefs.pickLanguage();
        for (int i = 0; i < CoverFlowCatalog.ALL_LANGS.length; i++) {
            if (CoverFlowCatalog.ALL_LANGS[i].equals(savedLang)) { langIndex = i; break; }
        }
        String savedPlat = Prefs.pickPlatform();
        for (int i = 0; i < CoverFlowCatalog.ALL_PLATFORMS.length; i++) {
            if (CoverFlowCatalog.ALL_PLATFORMS[i].equals(savedPlat)) { platformIndex = i; break; }
        }
        reload();
    }

    boolean isFullOpen() {
        return fullOpen;
    }

    boolean isRowFocused() {
        return rowFocused;
    }

    boolean isActionOpen() {
        return actionOpen;
    }

    boolean isSelectorOpen() {
        return selectorMode != SEL_NONE;
    }

    int focusedAccent() {
        return ambientColor;
    }

    void setRowFocused(boolean focused) {
        rowFocused = focused;
        if (focused) {
            rowSubZone = ROW_CARDS;
            if (items.isEmpty()) reload();
        } else {
            selectorMode = SEL_NONE;
            actionOpen = false;
        }
        invalidate.run();
    }

    void openFull() {
        fullOpen = true;
        fullSubZone = FULL_FLOW;
        reload();
        invalidate.run();
    }

    void closeFull() {
        fullOpen = false;
        actionOpen = false;
        selectorMode = SEL_NONE;
        invalidate.run();
    }

    void reload() {
        if (similarMode || searchMode) return;
        genres = Prefs.activeGenres();
        if (genres.isEmpty()) {
            items = new ArrayList<>();
            itemIndex = 0;
            smoothPos = 0f;
            return;
        }
        if (genreIndex < 0 || genreIndex >= genres.size()) genreIndex = 0;
        if (langIndex < 0 || langIndex >= CoverFlowCatalog.ALL_LANGS.length) langIndex = 0;
        if (platformIndex < 0 || platformIndex >= CoverFlowCatalog.ALL_PLATFORMS.length) platformIndex = 0;
        String g = genres.get(genreIndex);
        String lang = CoverFlowCatalog.ALL_LANGS[langIndex];
        String plat = CoverFlowCatalog.ALL_PLATFORMS[platformIndex];
        items = catalog.items(g, lang, plat, Prefs.mediaType(), Prefs.minRating());
        if (items.isEmpty()) itemIndex = 0;
        else if (itemIndex >= items.size()) itemIndex = items.size() - 1;
        smoothPos = itemIndex;
    }

    @Override
    public void onCatalogUpdated() {
        if (!similarMode && !searchMode) reload();
        invalidate.run();
    }

    boolean step(float dt) {
        boolean moving = false;
        if (shuffleTimer > 0f) {
            shuffleTimer = Math.max(0f, shuffleTimer - dt);
            shuffleStepAccum += dt;
            if (shuffleStepAccum >= 0.065f && items.size() > 1) {
                shuffleStepAccum = 0f;
                int next = rng.nextInt(items.size());
                if (next == shuffleDisplayIdx) next = (next + 1) % items.size();
                shuffleDisplayIdx = next;
                itemIndex = next;
                click.move();
            }
            moving = true;
            if (shuffleTimer == 0f) {
                itemIndex = Math.max(0, Math.min(items.size() - 1, shuffleTarget));
                shuffleDisplayIdx = itemIndex;
                shufflePop = 1f;
                click.open();
            }
        }
        if (shufflePop > 0f) {
            shufflePop = Math.max(0f, shufflePop - dt * 4.5f);
            moving = true;
        }
        float diff = itemIndex - smoothPos;
        if (Math.abs(diff) > 0.005f) {
            smoothPos += diff * Math.min(1f, dt * 11f);
            moving = true;
        } else {
            smoothPos = itemIndex;
        }
        float sDiff = targetRowScroll - rowScroll;
        if (Math.abs(sDiff) > 0.5f) {
            rowScroll += sDiff * Math.min(1f, dt * 15f);
            moving = true;
        } else {
            rowScroll = targetRowScroll;
        }
        int targetColor = (!items.isEmpty() && itemIndex >= 0 && itemIndex < items.size())
                ? items.get(itemIndex).accent : 0xFF2563EB;
        if (ambientColor != targetColor) {
            ambientColor = mixColor(ambientColor, targetColor, Math.min(1f, dt * 7f));
            moving = true;
        }
        return moving;
    }

    /** Handles D-Pad input when Full View, Selector, Action Modal, or In-Launcher Row is focused. */
    boolean onKeyDown(int keyCode, Runnable backToInputsCallback) {
        if (selectorMode != SEL_NONE) {
            return handleSelectorKey(keyCode);
        }
        if (actionOpen) {
            return handleActionKey(keyCode);
        }
        if (fullOpen) {
            return handleFullKey(keyCode);
        }
        if (rowFocused) {
            return handleRowKey(keyCode, backToInputsCallback);
        }
        return false;
    }

    private boolean handleSelectorKey(int keyCode) {
        int count = (selectorMode == SEL_GENRE) ? genres.size()
                : (selectorMode == SEL_LANG) ? CoverFlowCatalog.ALL_LANGS.length
                : CoverFlowCatalog.ALL_PLATFORMS.length;
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
                click.move();
                selectorMode = SEL_NONE;
                invalidate.run();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (selectorIndex > 0) { selectorIndex--; click.move(); invalidate.run(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (selectorIndex + 1 < count) { selectorIndex++; click.move(); invalidate.run(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                click.open();
                if (selectorMode == SEL_GENRE && selectorIndex >= 0 && selectorIndex < genres.size()) {
                    genreIndex = selectorIndex;
                } else if (selectorMode == SEL_LANG && selectorIndex >= 0 && selectorIndex < CoverFlowCatalog.ALL_LANGS.length) {
                    langIndex = selectorIndex;
                    Prefs.setPickLanguage(CoverFlowCatalog.ALL_LANGS[langIndex]);
                } else if (selectorMode == SEL_PLATFORM && selectorIndex >= 0 && selectorIndex < CoverFlowCatalog.ALL_PLATFORMS.length) {
                    platformIndex = selectorIndex;
                    Prefs.setPickPlatform(CoverFlowCatalog.ALL_PLATFORMS[platformIndex]);
                }
                selectorMode = SEL_NONE;
                similarMode = false;
                searchMode = false;
                itemIndex = 0;
                rowScroll = 0f;
                targetRowScroll = 0f;
                reload();
                invalidate.run();
                return true;
            default:
                return true;
        }
    }

    private boolean handleActionKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
                click.move();
                actionOpen = false;
                invalidate.run();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (actionIndex > 0) { actionIndex--; click.move(); invalidate.run(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (actionIndex + 1 < actions.size()) { actionIndex++; click.move(); invalidate.run(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                executeAction();
                return true;
            default:
                return true;
        }
    }

    private boolean handleRowKey(int keyCode, Runnable backToInputs) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
                rowFocused = false;
                click.move();
                if (backToInputs != null) backToInputs.run();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                click.move();
                if (rowSubZone == ROW_CARDS) {
                    rowSubZone = ROW_CONTROLS;
                    invalidate.run();
                } else {
                    rowFocused = false;
                    if (backToInputs != null) backToInputs.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (rowSubZone == ROW_CONTROLS) {
                    rowSubZone = ROW_CARDS;
                    click.move();
                    invalidate.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (rowSubZone == ROW_CONTROLS) {
                    if (controlIndex > 0) { controlIndex--; click.move(); invalidate.run(); }
                } else if (itemIndex > 0) {
                    itemIndex--;
                    click.move();
                    invalidate.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (rowSubZone == ROW_CONTROLS) {
                    if (controlIndex < 6) { controlIndex++; click.move(); invalidate.run(); }
                } else if (itemIndex + 1 < items.size()) {
                    itemIndex++;
                    click.move();
                    invalidate.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (rowSubZone == ROW_CONTROLS) {
                    activateControl(controlIndex, false);
                } else if (!items.isEmpty()) {
                    openActionModal();
                }
                return true;
            default:
                return false;
        }
    }

    private boolean handleFullKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
                click.move();
                closeFull();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                click.move();
                if (fullSubZone == FULL_FLOW) {
                    fullSubZone = FULL_CONTROLS;
                    invalidate.run();
                } else {
                    closeFull();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (fullSubZone == FULL_CONTROLS) {
                    fullSubZone = FULL_FLOW;
                    click.move();
                    invalidate.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (fullSubZone == FULL_CONTROLS) {
                    if (controlIndex > 0) { controlIndex--; click.move(); invalidate.run(); }
                } else if (itemIndex > 0) {
                    itemIndex--;
                    click.move();
                    invalidate.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (fullSubZone == FULL_CONTROLS) {
                    if (controlIndex < 6) { controlIndex++; click.move(); invalidate.run(); }
                } else if (itemIndex + 1 < items.size()) {
                    itemIndex++;
                    click.move();
                    invalidate.run();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (fullSubZone == FULL_CONTROLS) {
                    activateControl(controlIndex, true);
                } else if (!items.isEmpty()) {
                    openActionModal();
                }
                return true;
            default:
                return true;
        }
    }

    private void activateControl(int idx, boolean inFull) {
        click.open();
        switch (idx) {
            case 0: // Netflix-style Genre Selector
                selectorMode = SEL_GENRE;
                selectorIndex = Math.max(0, Math.min(genres.size() - 1, genreIndex));
                break;
            case 1: // Netflix-style Language Selector
                selectorMode = SEL_LANG;
                selectorIndex = Math.max(0, Math.min(CoverFlowCatalog.ALL_LANGS.length - 1, langIndex));
                break;
            case 2: // Netflix-style Platform Selector
                selectorMode = SEL_PLATFORM;
                selectorIndex = Math.max(0, Math.min(CoverFlowCatalog.ALL_PLATFORMS.length - 1, platformIndex));
                break;
            case 3: // Media type
                similarMode = false;
                searchMode = false;
                String cur = Prefs.mediaType();
                String next = "both".equals(cur) ? "movie" : "movie".equals(cur) ? "series" : "both";
                Prefs.setMediaType(next);
                itemIndex = 0;
                rowScroll = 0f;
                targetRowScroll = 0f;
                reload();
                break;
            case 4: // Search
                openSearchDialog(inFull);
                return;
            case 5: // Random Pick with visible roulette shuffle animation
                if (items.size() > 1) {
                    int n = itemIndex;
                    while (n == itemIndex) n = rng.nextInt(items.size());
                    shuffleTarget = n;
                    shuffleDisplayIdx = itemIndex;
                    shuffleStepAccum = 0f;
                    shuffleTimer = 0.48f;
                }
                if (inFull) fullSubZone = FULL_FLOW;
                else rowSubZone = ROW_CARDS;
                break;
            case 6: // Full View / Close
                if (inFull) closeFull();
                else openFull();
                break;
        }
        invalidate.run();
    }

    private void openSearchDialog(boolean inFull) {
        EditText field = new EditText(activity);
        field.setSingleLine(true);
        field.setHint("Search movies or series");
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        AlertDialog dialog = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Search")
                .setView(field)
                .setPositiveButton("Search", (d, which) -> runSearch(field.getText().toString(), inFull))
                .setNegativeButton("Cancel", null)
                .create();
        field.setOnEditorActionListener((v, action, event) -> {
            dialog.dismiss();
            runSearch(field.getText().toString(), inFull);
            return true;
        });
        dialog.show();
    }

    private void runSearch(String query, boolean inFull) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return;
        similarMode = false;
        searchMode = true;
        searchQuery = q;
        catalog.searchTitles(q, list -> {
            items = list;
            itemIndex = 0;
            smoothPos = 0f;
            rowScroll = 0f;
            targetRowScroll = 0f;
            if (!list.isEmpty()) {
                if (inFull) fullSubZone = FULL_FLOW;
                else rowSubZone = ROW_CARDS;
            }
            invalidate.run();
        });
    }

    private void openActionModal() {
        if (items.isEmpty()) return;
        CoverFlowCatalog.Item cur = items.get(itemIndex);
        actions.clear();
        PackageManager pm = activity.getPackageManager();

        // 1. Direct streaming offers from JustWatch (India)
        for (CoverFlowCatalog.Offer of : cur.offers) {
            if (HomeApps.launchIntent(pm, of.pkg) == null) continue;
            ActionItem ai = new ActionItem();
            ai.kind = 0;
            ai.offer = of;
            ai.label = "Watch on " + of.appName;
            actions.add(ai);
        }

        // Fallback search links if no direct JustWatch offer matched an installed app
        if (actions.isEmpty()) {
            addFallbackSearch(pm, "Netflix", "com.netflix.ninja", "https://www.netflix.com/search?q=" + Uri.encode(cur.title));
            addFallbackSearch(pm, "Prime Video", "com.amazon.amazonvideo.livingroom", "https://app.primevideo.com/search?phrase=" + Uri.encode(cur.title));
            addFallbackSearch(pm, "JioHotstar", "in.startv.hotstar", "https://www.hotstar.com/in/explore?search_query=" + Uri.encode(cur.title));
        }

        // 2. Watch Trailer (YouTube / NoTubeTV)
        ActionItem tr = new ActionItem();
        tr.kind = 2;
        tr.label = "Watch Trailer";
        actions.add(tr);

        // 3. Save / Remove My List
        ActionItem ml = new ActionItem();
        ml.kind = 5;
        ml.label = catalog.isInMyList(cur.id) ? "✓ Saved in My List (Remove)" : "+ Save to My List";
        actions.add(ml);

        // 4. More Like This
        ActionItem sim = new ActionItem();
        sim.kind = 3;
        sim.label = "More Like This";
        actions.add(sim);

        // 5. Already Seen / Hide
        ActionItem hide = new ActionItem();
        hide.kind = 4;
        hide.label = "Already Seen / Skip";
        actions.add(hide);

        actionIndex = 0;
        actionOpen = true;
        click.open();
        invalidate.run();
    }

    private void addFallbackSearch(PackageManager pm, String name, String pkg, String url) {
        if (HomeApps.launchIntent(pm, pkg) == null) return;
        ActionItem ai = new ActionItem();
        ai.kind = 1;
        ai.pkg = pkg;
        ai.fallbackUrl = url;
        ai.label = "Search in " + name;
        actions.add(ai);
    }

    private void executeAction() {
        if (actions.isEmpty() || items.isEmpty()) return;
        CoverFlowCatalog.Item cur = items.get(itemIndex);
        ActionItem ai = actions.get(actionIndex);
        click.open();
        actionOpen = false;

        switch (ai.kind) {
            case 0: // Direct JustWatch Android TV deep link
                launchOffer(ai.offer);
                break;
            case 1: // Fallback search URI in app
                launchUri(ai.fallbackUrl, ai.pkg);
                break;
            case 2: // Watch Trailer
                launchTrailer(cur);
                break;
            case 3: // More Like This
                similarMode = true;
                similarTitle = cur.title;
                catalog.fetchSimilar(cur, Prefs.minRating(), list -> {
                    if (!list.isEmpty()) {
                        items = list;
                        itemIndex = 0;
                        smoothPos = 0;
                    }
                    invalidate.run();
                });
                break;
            case 4: // Already Seen / Hide
                Prefs.hideTitle(cur.id);
                items.remove(itemIndex);
                if (itemIndex >= items.size()) itemIndex = Math.max(0, items.size() - 1);
                smoothPos = itemIndex;
                break;
            case 5: // Toggle My List
                catalog.toggleMyList(cur);
                if (!genres.isEmpty() && "My List".equals(genres.get(Math.min(genreIndex, genres.size() - 1)))) {
                    reload();
                }
                break;
        }
        invalidate.run();
    }

    private void launchOffer(CoverFlowCatalog.Offer of) {
        // 1. Try JustWatch's Android TV intent:// deep link (opens exact movie/series)
        if (of.deeplink != null && !of.deeplink.isEmpty()) {
            try {
                Intent i = Intent.parseUri(of.deeplink, Intent.URI_INTENT_SCHEME);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(i);
                return;
            } catch (Exception ignored) {}
        }
        // 2. Fallback to standardWebURL with package
        if (of.webUrl != null && !of.webUrl.isEmpty()) {
            if (launchUri(of.webUrl, of.pkg)) return;
        }
        // 3. Last resort: open app
        Intent launch = HomeApps.launchIntent(activity.getPackageManager(), of.pkg);
        if (launch != null) {
            try { activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) {}
        }
    }

    private boolean launchUri(String url, String pkg) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setPackage(pkg);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void launchTrailer(CoverFlowCatalog.Item cur) {
        catalog.resolveTrailerUrl(cur, url -> {
            PackageManager pm = activity.getPackageManager();
            String[] ytPkgs = {"com.google.android.youtube.tv", "com.ycngmn.notubetv"};
            for (String pkg : ytPkgs) {
                if (HomeApps.launchIntent(pm, pkg) != null && launchUri(url, pkg)) return;
            }
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {}
        });
    }

    // MARK: - Drawing: In-Launcher Row (inside Down Drawer)

    void drawInDrawer(Canvas c, int w, int h, float k) {
        float left = 80 * k;
        float right = 1840 * k;
        float barY = 702 * k;

        drawControlsBar(c, left, right, barY, k, false);

        float rowTop = 758 * k;
        float cardW = 148 * k;
        float cardH = 216 * k;
        float gap = 22 * k;

        if (items.isEmpty()) {
            subPaint.setTextSize(22 * k);
            subPaint.setColor(0x99FFFFFF);
            c.drawText("Loading recommendations…", left, rowTop + 96 * k, subPaint);
            return;
        }

        // Smoothly glide horizontal scroll so focused card stays in view
        float targetX = itemIndex * (cardW + gap);
        float maxW = right - left - cardW;
        if (targetX - targetRowScroll > maxW) targetRowScroll = targetX - maxW;
        if (targetX - targetRowScroll < 0) targetRowScroll = targetX;
        if (Math.abs(targetRowScroll - rowScroll) < 0.5f) rowScroll = targetRowScroll;

        // Lightweight shuffle indicator: sweeps highlight visibly across posters
        int displayIdx = (shuffleTimer > 0f && !items.isEmpty())
                ? Math.max(0, Math.min(items.size() - 1, shuffleDisplayIdx))
                : itemIndex;

        c.save();
        c.clipRect(left - 18 * k, rowTop - 20 * k, right + 18 * k, rowTop + cardH + 20 * k);
        for (int i = 0; i < items.size(); i++) {
            float cx = left + i * (cardW + gap) - rowScroll;
            if (cx + cardW < left - 24 * k || cx > right + 24 * k) continue;
            boolean foc = rowFocused && rowSubZone == ROW_CARDS && i == displayIdx;
            drawLauncherPoster(c, items.get(i), cx, rowTop, cardW, cardH, foc, k);
        }
        c.restore();

        // Only show movie title & ratings when focus is actually on a movie poster
        if (!rowFocused || rowSubZone != ROW_CARDS || displayIdx < 0 || displayIdx >= items.size()) return;
        CoverFlowCatalog.Item cur = items.get(displayIdx);
        float fy = rowTop + cardH + 38 * k;
        titlePaint.setTextSize(26 * k);
        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTextAlign(Paint.Align.LEFT);
        String t = TextUtils.ellipsize(cur.title, titlePaint, w * 0.45f, TextUtils.TruncateAt.END).toString();
        c.drawText(t, left, fy, titlePaint);

        float tx = left + titlePaint.measureText(t) + 18 * k;
        badgePaint.setTextSize(19 * k);
        badgePaint.setTextAlign(Paint.Align.LEFT);
        badgePaint.setColor(0xFFFBBF24);
        String scores = "★ " + cur.rating + " IMDb";
        if (cur.tomato >= 0) scores += "   🍅 " + cur.tomato + "%";
        c.drawText(scores, tx, fy, badgePaint);

        tx += badgePaint.measureText(scores) + 18 * k;
        subPaint.setTextSize(20 * k);
        subPaint.setColor(0x99FFFFFF);
        String extra = cur.year + (cur.runtime.isEmpty() ? "" : " · " + cur.runtime) + (cur.genres.isEmpty() ? "" : " · " + cur.genres);
        c.drawText(extra, tx, fy, subPaint);
    }

    private void drawLauncherPoster(Canvas c, CoverFlowCatalog.Item item, float x, float y, float w, float h, boolean focused, float k) {
        float sc = focused ? (1.13f + (shufflePop > 0f ? 0.05f * (float) Math.sin(shufflePop * Math.PI) : 0f)) : 1f;
        float cx = x + w / 2f, cy = y + h / 2f;
        float r = 14 * k;

        c.save();
        if (sc != 1f) c.scale(sc, sc, cx, cy);
        rect.set(x, y, x + w, y + h);

        Bitmap bmp = catalog.poster(item);
        if (bmp != null) {
            imgPaint.setAlpha(255);
            c.drawBitmap(bmp, null, rect, imgPaint);
        } else {
            fill.setColor(item.accent);
            c.drawRoundRect(rect, r, r, fill);
            subPaint.setTextSize(18 * k);
            subPaint.setColor(0xFFFFFFFF);
            c.drawText(TextUtils.ellipsize(item.title, subPaint, w - 16 * k, TextUtils.TruncateAt.END).toString(),
                    x + 10 * k, y + h * 0.5f, subPaint);
        }

        border.setStrokeWidth(focused ? 4.0f * k : 1.2f * k);
        border.setColor(focused ? 0xFFFFFFFF : 0x22FFFFFF);
        c.drawRoundRect(rect, r, r, border);
        c.restore();
    }

    private void drawControlsBar(Canvas c, float left, float right, float y, float k, boolean inFull) {
        String title = searchMode ? ("Search: " + searchQuery)
                : similarMode ? ("Similar to " + similarTitle)
                : "Worth Watching";
        subPaint.setTextSize(20 * k);
        subPaint.setColor(0xB3FFFFFF);
        c.drawText(title, left, y + 26 * k, subPaint);

        pillPaint.setTextSize(17 * k);
        pillPaint.setTextAlign(Paint.Align.CENTER);

        String gLabel = (genres.isEmpty() ? "Top Rated" : genres.get(Math.min(genreIndex, genres.size() - 1))) + " ▾";
        String lLabel = CoverFlowCatalog.ALL_LANGS[Math.min(langIndex, CoverFlowCatalog.ALL_LANGS.length - 1)] + " ▾";
        String pLabel = CoverFlowCatalog.ALL_PLATFORMS[Math.min(platformIndex, CoverFlowCatalog.ALL_PLATFORMS.length - 1)] + " ▾";
        String mt = Prefs.mediaType();
        String tLabel = "movie".equals(mt) ? "Movies" : "series".equals(mt) ? "Series" : "Movies & Series";

        String[] labels = {
            gLabel,
            lLabel,
            pLabel,
            tLabel,
            "Search",
            "Random Pick",
            inFull ? "Launcher View" : "Full View"
        };

        float x = left + subPaint.measureText(title) + 20 * k;
        boolean ctrlFocused = inFull ? (fullSubZone == FULL_CONTROLS) : (rowFocused && rowSubZone == ROW_CONTROLS);

        for (int i = 0; i < labels.length; i++) {
            float pw = pillPaint.measureText(labels[i]) + 24 * k, ph = 36 * k;
            float px = (i == 6) ? (right - pw) : x;
            rect.set(px, y, px + pw, y + ph);
            boolean foc = ctrlFocused && controlIndex == i;
            if (foc) fill.setColor(0xFFFFFFFF);
            else if (i == 5) fill.setColor(0x33FBBF24);
            else fill.setColor(0x1EFFFFFF);
            c.drawRoundRect(rect, ph / 2, ph / 2, fill);
            pillPaint.setColor(foc ? 0xFF111113 : (i == 5 ? 0xFFFBBF24 : 0xEBFFFFFF));
            c.drawText(labels[i], rect.centerX(), rect.centerY() + Ui.halfCap(pillPaint), pillPaint);
            if (i < 6) x += pw + 8 * k;
        }
    }

    // MARK: - Drawing: Full-Screen 3D Cover Flow & Action Modal

    void drawFull(Canvas c, int w, int h, float k) {
        if (!fullOpen) return;

        c.drawColor(0xFF060912);
        if (cachedGlow == null || cachedGlowColor != ambientColor || cachedGlowW != w || cachedGlowH != h) {
            cachedGlowColor = ambientColor;
            cachedGlowW = w;
            cachedGlowH = h;
            cachedGlow = new RadialGradient(
                    w * 0.5f, h * 0.52f, w * 0.58f,
                    new int[]{Ui.alpha(ambientColor, 0.42f), Ui.alpha(ambientColor, 0.12f), 0x00000000},
                    new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
        }
        fill.setShader(cachedGlow);
        c.drawRect(0, 0, w, h, fill);
        fill.setShader(null);

        drawControlsBar(c, 80 * k, w - 80 * k, 52 * k, k, true);

        if (!items.isEmpty()) {
            drawCoverFlow3D(c, w, h, k);
            drawFullFooter(c, w, h, k);
        }

        if (selectorMode != SEL_NONE) {
            drawSelectorModal(c, w, h, k);
        } else if (actionOpen) {
            drawActionModal(c, w, h, k);
        }
    }

    void drawModalIfOpen(Canvas c, int w, int h, float k) {
        if (fullOpen) return;
        if (selectorMode != SEL_NONE) {
            drawSelectorModal(c, w, h, k);
        } else if (actionOpen) {
            drawActionModal(c, w, h, k);
        }
    }

    /** Netflix-style translucent dark scrim + centered vertical Genre / Language selector. */
    private void drawSelectorModal(Canvas c, int w, int h, float k) {
        fill.setColor(0xE607090F);
        c.drawRect(0, 0, w, h, fill);

        int mode = selectorMode;
        int count = mode == SEL_GENRE ? genres.size()
                : mode == SEL_LANG ? CoverFlowCatalog.ALL_LANGS.length
                : CoverFlowCatalog.ALL_PLATFORMS.length;
        int active = mode == SEL_GENRE ? genreIndex
                : mode == SEL_LANG ? langIndex
                : platformIndex;

        titlePaint.setTextSize(30 * k);
        titlePaint.setColor(0x99FFFFFF);
        titlePaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(mode == SEL_GENRE ? "Categories" : mode == SEL_LANG ? "Language" : "Streaming App", w * 0.5f, 150 * k, titlePaint);

        int maxVisible = 7;
        int start = 0;
        if (count > maxVisible) {
            start = Math.max(0, Math.min(count - maxVisible, selectorIndex - maxVisible / 2));
        }
        int end = Math.min(count, start + maxVisible);

        float rowW = 420 * k, rowH = 66 * k, gap = 10 * k;
        float totalH = (end - start) * (rowH + gap) - gap;
        float top = (h - totalH) * 0.52f;
        float left = (w - rowW) * 0.5f;

        pillPaint.setTextSize(26 * k);
        pillPaint.setTextAlign(Paint.Align.CENTER);

        for (int i = start; i < end; i++) {
            float ry = top + (i - start) * (rowH + gap);
            boolean sel = (i == selectorIndex);
            boolean cur = (i == active);
            String label = mode == SEL_GENRE ? genres.get(i)
                    : mode == SEL_LANG ? CoverFlowCatalog.ALL_LANGS[i]
                    : CoverFlowCatalog.ALL_PLATFORMS[i];
            if (cur) label = "✓  " + label;

            rect.set(left, ry, left + rowW, ry + rowH);
            if (sel) {
                fill.setColor(0xFFFFFFFF);
                c.drawRoundRect(rect, rowH / 2f, rowH / 2f, fill);
                pillPaint.setColor(0xFF111113);
            } else {
                fill.setColor(cur ? 0x22FFFFFF : 0x00000000);
                if (cur) c.drawRoundRect(rect, rowH / 2f, rowH / 2f, fill);
                pillPaint.setColor(cur ? 0xFFFFFFFF : 0x99FFFFFF);
            }
            c.drawText(label, rect.centerX(), rect.centerY() + Ui.halfCap(pillPaint), pillPaint);
        }
    }

    private void drawCoverFlow3D(Canvas c, int w, int h, float k) {
        float cx = w * 0.5f, cy = h * 0.46f;
        float cardW = 248 * k, cardH = 364 * k, radius = 18 * k;
        int centerIdx = Math.round(smoothPos);
        for (int step = 3; step >= 0; step--) {
            if (step == 0) drawCard3D(c, centerIdx, cx, cy, cardW, cardH, radius, k);
            else {
                drawCard3D(c, centerIdx - step, cx, cy, cardW, cardH, radius, k);
                drawCard3D(c, centerIdx + step, cx, cy, cardW, cardH, radius, k);
            }
        }
    }

    private void drawCard3D(Canvas c, int idx, float cx, float cy, float cardW, float cardH, float radius, float k) {
        if (idx < 0 || idx >= items.size()) return;
        float d = idx - smoothPos, abs = Math.abs(d);
        if (abs > 3.2f) return;

        CoverFlowCatalog.Item item = items.get(idx);
        Bitmap bmp = catalog.poster(item);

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

        if (bmp != null) {
            c.save();
            c.translate(0, cardH + 12 * k);
            c.scale(1f, -0.32f, cardW / 2f, 0);
            reflectPaint.setAlpha(Math.round(55 * alpha));
            c.drawBitmap(bmp, null, rect, reflectPaint);
            c.restore();
        }

        if (bmp != null) {
            imgPaint.setAlpha(Math.round(255 * alpha));
            c.drawBitmap(bmp, null, rect, imgPaint);
        } else {
            fill.setColor(Ui.alpha(item.accent, alpha));
            c.drawRoundRect(rect, radius, radius, fill);
        }

        border.setStrokeWidth((abs < 0.35f && fullSubZone == FULL_FLOW) ? 4.0f * k : 1.5f * k);
        border.setColor((abs < 0.35f && fullSubZone == FULL_FLOW) ? 0xFFFFFFFF : Ui.alpha(0xFFFFFFFF, 0.20f * alpha));
        c.drawRoundRect(rect, radius, radius, border);
        c.restore();
    }

    private void drawFullFooter(Canvas c, int w, int h, float k) {
        CoverFlowCatalog.Item cur = items.get(itemIndex);
        float left = 80 * k, bottom = h - 52 * k;

        badgePaint.setTextSize(19 * k);
        badgePaint.setTextAlign(Paint.Align.LEFT);
        badgePaint.setColor(0xFFFBBF24);
        String score = "★ " + cur.rating + " IMDb" + (cur.tomato >= 0 ? "   🍅 " + cur.tomato + "%" : "");
        c.drawText(score, left, bottom - 92 * k, badgePaint);

        subPaint.setTextSize(21 * k);
        subPaint.setColor(0xAAFFFFFF);
        String meta = cur.year + (cur.runtime.isEmpty() ? "" : " · " + cur.runtime) + (cur.genres.isEmpty() ? "" : " · " + cur.genres);
        c.drawText(meta, left + badgePaint.measureText(score) + 20 * k, bottom - 92 * k, subPaint);

        titlePaint.setTextSize(40 * k);
        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(TextUtils.ellipsize(cur.title, titlePaint, w * 0.78f, TextUtils.TruncateAt.END).toString(),
                left, bottom - 40 * k, titlePaint);

        subPaint.setTextSize(20 * k);
        subPaint.setColor(0x99FFFFFF);
        c.drawText(TextUtils.ellipsize(cur.desc == null ? "" : cur.desc, subPaint, w * 0.78f, TextUtils.TruncateAt.END).toString(),
                left, bottom - 4 * k, subPaint);
    }

    private void drawActionModal(Canvas c, int w, int h, float k) {
        fill.setColor(0xCC000000);
        c.drawRect(0, 0, w, h, fill);

        if (items.isEmpty() || itemIndex < 0 || itemIndex >= items.size()) return;
        CoverFlowCatalog.Item cur = items.get(itemIndex);
        float mw = 920 * k, rowH = 54 * k;
        float posterW = 210 * k, posterH = 306 * k;
        float descH = (cur.desc != null && !cur.desc.isEmpty()) ? 78 * k : 12 * k;
        float rightContentH = 104 * k + descH + actions.size() * (rowH + 8 * k);
        float mh = Math.max(posterH + 64 * k, rightContentH + 48 * k);
        float left = (w - mw) / 2f, top = (h - mh) / 2f;

        rect.set(left, top, left + mw, top + mh);
        fill.setColor(0xF5141720);
        c.drawRoundRect(rect, 26 * k, 26 * k, fill);
        border.setStrokeWidth(1.5f * k);
        border.setColor(0x33FFFFFF);
        c.drawRoundRect(rect, 26 * k, 26 * k, border);

        // Left: Poster thumbnail
        float px = left + 32 * k, py = top + 32 * k;
        rect.set(px, py, px + posterW, py + posterH);
        Bitmap bmp = catalog.poster(cur);
        if (bmp != null) {
            imgPaint.setAlpha(255);
            c.drawBitmap(bmp, null, rect, imgPaint);
        } else {
            fill.setColor(cur.accent);
            c.drawRoundRect(rect, 16 * k, 16 * k, fill);
        }
        border.setStrokeWidth(1.5f * k);
        border.setColor(0x28FFFFFF);
        c.drawRoundRect(rect, 16 * k, 16 * k, border);

        // Right: Title, Ratings, Synopsis, Action Buttons
        float rx = px + posterW + 32 * k;
        float rw = mw - posterW - 96 * k;

        titlePaint.setTextSize(30 * k);
        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTextAlign(Paint.Align.LEFT);
        String heading = cur.title + (cur.year.isEmpty() ? "" : " (" + cur.year + ")");
        c.drawText(TextUtils.ellipsize(heading, titlePaint, rw, TextUtils.TruncateAt.END).toString(),
                rx, top + 58 * k, titlePaint);

        badgePaint.setTextSize(18 * k);
        badgePaint.setTextAlign(Paint.Align.LEFT);
        badgePaint.setColor(0xFFFBBF24);
        String scores = "★ " + cur.rating + " IMDb" + (cur.tomato >= 0 ? "   🍅 " + cur.tomato + "%" : "");
        c.drawText(scores, rx, top + 90 * k, badgePaint);

        subPaint.setTextSize(18 * k);
        subPaint.setColor(0x99FFFFFF);
        String meta = (cur.runtime.isEmpty() ? "" : cur.runtime) + (cur.genres.isEmpty() ? "" : (cur.runtime.isEmpty() ? "" : " · ") + cur.genres);
        c.drawText(meta, rx + badgePaint.measureText(scores) + 16 * k, top + 90 * k, subPaint);

        float ry = top + 112 * k;
        if (cur.desc != null && !cur.desc.isEmpty()) {
            subPaint.setTextSize(17 * k);
            subPaint.setColor(0xC2FFFFFF);
            StaticLayout sl = StaticLayout.Builder.obtain(cur.desc, 0, cur.desc.length(), subPaint, Math.max(100, Math.round(rw)))
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(3)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build();
            c.save();
            c.translate(rx, ry);
            sl.draw(c);
            c.restore();
            ry += 78 * k;
        } else {
            ry += 12 * k;
        }

        pillPaint.setTextSize(20 * k);
        pillPaint.setTextAlign(Paint.Align.LEFT);
        for (int i = 0; i < actions.size(); i++) {
            boolean sel = (i == actionIndex);
            rect.set(rx, ry, rx + rw, ry + rowH);
            fill.setColor(sel ? 0xFFFFFFFF : 0x1AFFFFFF);
            c.drawRoundRect(rect, 14 * k, 14 * k, fill);
            pillPaint.setColor(sel ? 0xFF111113 : 0xF0FFFFFF);
            c.drawText(actions.get(i).label, rect.left + 22 * k, rect.centerY() + Ui.halfCap(pillPaint), pillPaint);
            ry += rowH + 8 * k;
        }
    }

    private static int mixColor(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 255) * (1 - f) + ((b >> 16) & 255) * f);
        int g = Math.round(((a >> 8) & 255) * (1 - f) + ((b >> 8) & 255) * f);
        int bl = Math.round((a & 255) * (1 - f) + (b & 255) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
}
