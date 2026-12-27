package id.fbclean.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import id.fbclean.config.ConfigStore;
import id.fbclean.config.ModConfig;
import id.fbclean.dex.DexCacheSchema;
import id.fbclean.dex.DexTargetResolver;
import id.fbclean.hooks.AdFilterHooks;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reliable long-press trigger on FbMainTabActivity's Facebook logo & navigation tabs
 * using a Window.Callback touch interceptor (immune to Litho/Navbar view recycling &
 * OnLongClickListener overwrites), paired with a high-contrast Pure-Java AlertDialog.
 */
public final class MenuDialogHook {
    private static final String TAG = "FBClean";
    private static final long LONG_PRESS_MS = 550L;

    // Explicit high-contrast dark palette so text is always crisp regardless of Facebook's Light/Dark Activity theme
    private static final int COLOR_BG_SURFACE = Color.parseColor("#18191A");
    private static final int COLOR_BG_CARD = Color.parseColor("#242526");
    private static final int COLOR_BG_INPUT = Color.parseColor("#2E3033");
    private static final int COLOR_TEXT_PRIMARY = Color.parseColor("#F0F2F5");
    private static final int COLOR_TEXT_SECONDARY = Color.parseColor("#B0B3B8");
    private static final int COLOR_ACCENT_BLUE = Color.parseColor("#4E9AF1");
    private static final int COLOR_BTN_PRIMARY = Color.parseColor("#1877F2");
    private static final int COLOR_BTN_NEUTRAL = Color.parseColor("#3A3B3C");
    private static final int COLOR_BTN_DANGER = Color.parseColor("#8B2635");

    public interface MainTabListener {
        void onMainTabReady(Activity activity);
    }

    private final ConfigStore configStore;
    private final DexTargetResolver resolver;
    private final AdFilterHooks hooks;
    private final MainTabListener mainTabListener;
    private final Runnable onRescanRequested;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean dialogShowing = new AtomicBoolean(false);
    private final Map<Activity, Window.Callback> installedProxies = new WeakHashMap<>();

    public MenuDialogHook(ConfigStore configStore,
                          DexTargetResolver resolver,
                          AdFilterHooks hooks,
                          MainTabListener mainTabListener,
                          Runnable onRescanRequested) {
        this.configStore = configStore;
        this.resolver = resolver;
        this.hooks = hooks;
        this.mainTabListener = mainTabListener;
        this.onRescanRequested = onRescanRequested;
    }

    public void install(Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity act, Bundle savedInstanceState) {
                if (mainTabListener != null) {
                    mainTabListener.onMainTabReady(act);
                }
                if (isMainTabActivity(act)) {
                    Log.i(TAG, "FbMainTabActivity detected, installing Window.Callback long-press trigger");
                    installWindowTrigger(act);
                }
            }

            @Override
            public void onActivityResumed(Activity act) {
                if (isMainTabActivity(act)) {
                    installWindowTrigger(act);
                }
            }

            @Override public void onActivityStarted(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle outState) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
        Log.i(TAG, "MenuDialogHook installed via Application.registerActivityLifecycleCallbacks");
    }

    private static boolean isMainTabActivity(Activity act) {
        if (act == null) return false;
        String name = act.getClass().getName();
        return name.endsWith(".FbMainTabActivity") || name.endsWith("FbMainTabActivity");
    }

    private void installWindowTrigger(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        Window window = activity.getWindow();
        if (window == null) return;
        Window.Callback orig = window.getCallback();
        if (orig == null) return;
        // Skip only if our exact proxy is still the active Window.Callback; re-wrap if FB replaced it
        if (orig == installedProxies.get(activity)) return;

        final int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final TouchHoldState state = new TouchHoldState();

        Window.Callback proxy = (Window.Callback) Proxy.newProxyInstance(
                Window.Callback.class.getClassLoader(),
                new Class<?>[]{Window.Callback.class},
                (p, method, args) -> {
                    if ("dispatchTouchEvent".equals(method.getName())
                            && args != null && args.length == 1 && args[0] instanceof MotionEvent) {
                        MotionEvent ev = (MotionEvent) args[0];
                        Activity act = actRef.get();
                        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                            handleTouchEvent(act, orig, ev, state, touchSlop);
                            if (state.consumeUntilUp) {
                                int action = ev.getActionMasked();
                                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                                    state.consumeUntilUp = false;
                                }
                                return Boolean.TRUE;
                            }
                        }
                    }
                    try {
                        return method.invoke(orig, args);
                    } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });

        window.setCallback(proxy);
        installedProxies.put(activity, proxy);
        Log.i(TAG, "Installed persistent Window.Callback long-press trigger on FbMainTabActivity");
    }

    private static final class TouchHoldState {
        float downX;
        float downY;
        boolean tracking;
        boolean consumeUntilUp;
        Runnable pendingTrigger;
    }

    private void handleTouchEvent(Activity act, Window.Callback orig, MotionEvent ev,
                                  TouchHoldState state, int touchSlop) {
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                cancelPending(state);
                state.consumeUntilUp = false;
                if (dialogShowing.get() || ev.getPointerCount() != 1) return;

                Window win = act.getWindow();
                View decor = win != null ? win.getDecorView() : null;
                if (decor == null) return;

                float rawX = ev.getRawX();
                float rawY = ev.getRawY();
                int screenH = decor.getHeight();
                // Fast-path: ignore touches in the middle of the feed (zero view-tree walk on normal scroll!)
                if (screenH > 0 && rawY > screenH * 0.28f && rawY < screenH * 0.82f) {
                    return;
                }

                View hit = findHitTriggerView(decor, rawX, rawY, false, 0, new int[2]);
                if (hit == null) return;

                final String hitLabel = describeView(hit);
                state.downX = rawX;
                state.downY = rawY;
                state.tracking = true;
                state.pendingTrigger = () -> {
                    state.tracking = false;
                    state.pendingTrigger = null;
                    if (act.isFinishing() || act.isDestroyed() || dialogShowing.get()) return;
                    state.consumeUntilUp = true;
                    try {
                        decor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    } catch (Throwable ignored) {
                    }
                    // Cancel Facebook's ongoing touch sequence so releasing finger does not trigger a click
                    try {
                        long now = SystemClock.uptimeMillis();
                        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL,
                                state.downX, state.downY, 0);
                        orig.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    } catch (Throwable ignored) {
                    }
                    Log.i(TAG, "FB Clean menu triggered by long-press on: " + hitLabel);
                    try {
                        showModDialog(act);
                    } catch (Throwable t) {
                        dialogShowing.set(false);
                        Log.e(TAG, "Failed showing FB Clean dialog", t);
                    }
                };
                mainHandler.postDelayed(state.pendingTrigger, LONG_PRESS_MS);
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (state.tracking) {
                    float dx = Math.abs(ev.getRawX() - state.downX);
                    float dy = Math.abs(ev.getRawY() - state.downY);
                    if (dx > touchSlop || dy > touchSlop) {
                        cancelPending(state);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                cancelPending(state);
                break;
            }
            default:
                break;
        }
    }

    private void cancelPending(TouchHoldState state) {
        state.tracking = false;
        if (state.pendingTrigger != null) {
            mainHandler.removeCallbacks(state.pendingTrigger);
            state.pendingTrigger = null;
        }
    }

    private View findHitTriggerView(View node, float rawX, float rawY,
                                    boolean insideTabBar, int depth, int[] loc) {
        if (node == null || depth > 22 || !node.isShown()) return null;

        int w = node.getWidth();
        int h = node.getHeight();
        if (w <= 0 || h <= 0) return null;

        node.getLocationOnScreen(loc);
        boolean inside = rawX >= loc[0] && rawX <= (loc[0] + w)
                && rawY >= loc[1] && rawY <= (loc[1] + h);
        if (!inside) return null;

        String clsName = node.getClass().getName();
        CharSequence descCs = node.getContentDescription();
        String desc = descCs != null ? descCs.toString().toLowerCase(Locale.ROOT) : "";

        // 1. Facebook top-left header logo (works in English & Indonesian locales)
        if (desc.contains("facebook logo") || desc.contains("logo facebook")
                || clsName.contains("WordmarkNavigationBar")) {
            // If WordmarkNavigationBar container itself, check children first for the exact logo view,
            // or match only its left logo area (first 40% of width) so search/messenger icons stay untouched
            if (clsName.contains("WordmarkNavigationBar")) {
                if (node instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) node;
                    for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                        View hit = findHitTriggerView(vg.getChildAt(i), rawX, rawY, false, depth + 1, loc);
                        if (hit != null) return hit;
                    }
                }
                if (rawX <= loc[0] + w * 0.42f) {
                    return node;
                }
                return null;
            }
            return node;
        }

        // 2. Navigation tab items ("Home, tab 1 of 6" .. "Menu, tab 6 of 6")
        boolean isTabDesc = desc.contains("tab ") || desc.contains("menu,") || desc.contains("beranda");
        if (isTabDesc && node.isClickable()) {
            return node;
        }

        boolean nowInTabBar = insideTabBar
                || clsName.contains("TabBarContainerLayout")
                || clsName.contains("TabBar")
                || clsName.contains("NavigationTab");

        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View hit = findHitTriggerView(vg.getChildAt(i), rawX, rawY, nowInTabBar, depth + 1, loc);
                if (hit != null) return hit;
            }
            if (nowInTabBar && node.isClickable() && vg.getChildCount() <= 4 && w < 400) {
                return node;
            }
        } else if (nowInTabBar && node.isClickable()) {
            return node;
        }
        return null;
    }

    private static String describeView(View v) {
        CharSequence d = v.getContentDescription();
        if (d != null && d.length() > 0) return d.toString();
        return v.getClass().getSimpleName();
    }

    public void showModDialog(Activity activity) {
        if (!dialogShowing.compareAndSet(false, true)) return;
        try {
            showModDialogInternal(activity);
        } catch (Throwable t) {
            dialogShowing.set(false);
            throw t;
        }
    }

    private void showModDialogInternal(Activity activity) {
        Context ctx = new ContextThemeWrapper(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        ModConfig draft = configStore.getConfig().copy();
        int pad = dp(ctx, 16);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setBackgroundColor(COLOR_BG_SURFACE);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(ctx, 12), pad, pad);
        root.setBackgroundColor(COLOR_BG_SURFACE);
        scroll.addView(root);

        // Status banner card
        DexCacheSchema cache = resolver.getLatestCache();
        String breakdown = hooks.formatBlockedSummary();
        String statusText = "FB " + resolver.getVersionName() + " (" + resolver.getVersionCode() + ")\n"
                + "DexKit: " + (cache != null ? (cache.scannedDexCount + " DEX / " + cache.totalDiscoveredTargets() + " targets") : "scanning...")
                + "  •  Hooks: " + hooks.getActiveHookCount()
                + "  •  Blocked: " + hooks.getTotalBlockedCount()
                + (breakdown.isEmpty() ? "" : "\n" + breakdown);
        TextView statusView = new TextView(ctx);
        statusView.setText(statusText);
        statusView.setTextColor(COLOR_TEXT_SECONDARY);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusView.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        statusView.setBackground(roundedRect(ctx, COLOR_BG_CARD, 10));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.bottomMargin = dp(ctx, 12);
        root.addView(statusView, statusLp);

        // Quick preset row
        LinearLayout presetRow = new LinearLayout(ctx);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnBasic = makeStyledButton(ctx, "Basic Block", COLOR_BTN_PRIMARY);
        Button btnAll = makeStyledButton(ctx, "Block All", COLOR_BTN_NEUTRAL);
        presetRow.addView(btnBasic, weightedLp(ctx, 0, 4));
        presetRow.addView(btnAll, weightedLp(ctx, 4, 0));
        root.addView(presetRow);

        // NewsFeed section (9 switches)
        addSectionHeader(ctx, root, "NewsFeed Filters");
        Switch swSponsored = addSwitch(ctx, root, "Sponsored Posts", draft.blockSponsoredPosts);
        Switch swPromoted = addSwitch(ctx, root, "Promoted Posts", draft.blockPromotedPosts);
        Switch swSuggested = addSwitch(ctx, root, "Suggested Posts", draft.blockSuggestedPosts);
        Switch swAffiliate = addSwitch(ctx, root, "Affiliate Cards", draft.blockAffiliateCards);
        Switch swReelsFeed = addSwitch(ctx, root, "Reels in Feed", draft.blockReelsInFeed);
        Switch swStoriesFeed = addSwitch(ctx, root, "Stories in Feed", draft.blockStoriesInFeed);
        Switch swTopStories = addSwitch(ctx, root, "Top Stories Header", draft.blockTopStoriesHeader);
        Switch swGroupPosts = addSwitch(ctx, root, "Group Posts", draft.blockGroupPosts);
        Switch swPymk = addSwitch(ctx, root, "People You May Know (PYMK)", draft.blockPymk);

        // Other Surfaces section (4 switches)
        addSectionHeader(ctx, root, "Other Surfaces");
        Switch swMarketplace = addSwitch(ctx, root, "Marketplace Ads", draft.blockMarketplaceAds);
        Switch swProfile = addSwitch(ctx, root, "Profile / Page Sponsored", draft.blockProfileSponsored);
        Switch swSearch = addSwitch(ctx, root, "Search Sponsored", draft.blockSearchSponsored);
        Switch swReelsAds = addSwitch(ctx, root, "Reels Viewer Ads", draft.blockReelsAds);

        // Keywords & Auto-backup
        addSectionHeader(ctx, root, "Keyword Filter & Backup");
        Switch swAutoBackup = addSwitch(ctx, root, "Auto-backup JSON (Documents/FBClean)", draft.autoBackup);

        EditText kwInput = new EditText(ctx);
        kwInput.setHint("Keywords separated by comma (e.g. pinjol, promo)");
        kwInput.setHintTextColor(COLOR_TEXT_SECONDARY);
        kwInput.setTextColor(COLOR_TEXT_PRIMARY);
        kwInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        kwInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        kwInput.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        kwInput.setBackground(roundedRect(ctx, COLOR_BG_INPUT, 8));
        kwInput.setText(joinCsv(draft.keywordFilters));
        LinearLayout.LayoutParams kwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kwLp.topMargin = dp(ctx, 6);
        kwLp.bottomMargin = dp(ctx, 12);
        root.addView(kwInput, kwLp);

        // Utility buttons row 1: Export / Import
        LinearLayout ioRow = new LinearLayout(ctx);
        ioRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnExport = makeStyledButton(ctx, "Export JSON", COLOR_BTN_NEUTRAL);
        Button btnImport = makeStyledButton(ctx, "Import JSON", COLOR_BTN_NEUTRAL);
        ioRow.addView(btnExport, weightedLp(ctx, 0, 4));
        ioRow.addView(btnImport, weightedLp(ctx, 4, 0));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(ctx, 8);
        root.addView(ioRow, rowLp);

        // Utility buttons row 2: Rescan / Reset / Restart
        LinearLayout utilRow = new LinearLayout(ctx);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnRescan = makeStyledButton(ctx, "Rescan", COLOR_BTN_NEUTRAL);
        Button btnReset = makeStyledButton(ctx, "Reset", COLOR_BTN_NEUTRAL);
        Button btnRestart = makeStyledButton(ctx, "Restart FB", COLOR_BTN_DANGER);
        utilRow.addView(btnRescan, weightedLp(ctx, 0, 3));
        utilRow.addView(btnReset, weightedLp(ctx, 3, 3));
        utilRow.addView(btnRestart, weightedLp(ctx, 3, 0));
        root.addView(utilRow);

        Runnable syncUiFromDraft = () -> {
            swSponsored.setChecked(draft.blockSponsoredPosts);
            swPromoted.setChecked(draft.blockPromotedPosts);
            swSuggested.setChecked(draft.blockSuggestedPosts);
            swAffiliate.setChecked(draft.blockAffiliateCards);
            swReelsFeed.setChecked(draft.blockReelsInFeed);
            swStoriesFeed.setChecked(draft.blockStoriesInFeed);
            swTopStories.setChecked(draft.blockTopStoriesHeader);
            swGroupPosts.setChecked(draft.blockGroupPosts);
            swPymk.setChecked(draft.blockPymk);
            swMarketplace.setChecked(draft.blockMarketplaceAds);
            swProfile.setChecked(draft.blockProfileSponsored);
            swSearch.setChecked(draft.blockSearchSponsored);
            swReelsAds.setChecked(draft.blockReelsAds);
            swAutoBackup.setChecked(draft.autoBackup);
            kwInput.setText(joinCsv(draft.keywordFilters));
        };

        Runnable collectDraftFromUi = () -> {
            draft.blockSponsoredPosts = swSponsored.isChecked();
            draft.blockPromotedPosts = swPromoted.isChecked();
            draft.blockSuggestedPosts = swSuggested.isChecked();
            draft.blockAffiliateCards = swAffiliate.isChecked();
            draft.blockReelsInFeed = swReelsFeed.isChecked();
            draft.blockStoriesInFeed = swStoriesFeed.isChecked();
            draft.blockTopStoriesHeader = swTopStories.isChecked();
            draft.blockGroupPosts = swGroupPosts.isChecked();
            draft.blockPymk = swPymk.isChecked();
            draft.blockMarketplaceAds = swMarketplace.isChecked();
            draft.blockProfileSponsored = swProfile.isChecked();
            draft.blockSearchSponsored = swSearch.isChecked();
            draft.blockReelsAds = swReelsAds.isChecked();
            draft.autoBackup = swAutoBackup.isChecked();
            draft.setKeywordFilters(splitCsv(kwInput.getText().toString()));
        };

        btnBasic.setOnClickListener(v -> {
            draft.applyBasicPreset();
            syncUiFromDraft.run();
        });
        btnAll.setOnClickListener(v -> {
            draft.applyBlockAllPreset();
            syncUiFromDraft.run();
        });

        AlertDialog mainDialog = new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("FB Clean — Ad & Feed Blocker")
                .setView(scroll)
                .setPositiveButton("Save", (d, w) -> {
                    collectDraftFromUi.run();
                    configStore.save(draft);
                    Toast.makeText(activity, "Saved (" + draft.countEnabledAdToggles() + "/13 active)", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .create();

        mainDialog.setOnDismissListener(d -> dialogShowing.set(false));

        btnExport.setOnClickListener(v -> {
            collectDraftFromUi.run();
            configStore.save(draft);
            String json = configStore.exportNow();
            showExportJsonDialog(ctx, activity, json);
        });

        btnImport.setOnClickListener(v -> showImportJsonDialog(ctx, activity, imported -> {
            ModConfig c = imported.copy();
            draft.blockSponsoredPosts = c.blockSponsoredPosts;
            draft.blockPromotedPosts = c.blockPromotedPosts;
            draft.blockSuggestedPosts = c.blockSuggestedPosts;
            draft.blockAffiliateCards = c.blockAffiliateCards;
            draft.blockReelsInFeed = c.blockReelsInFeed;
            draft.blockStoriesInFeed = c.blockStoriesInFeed;
            draft.blockTopStoriesHeader = c.blockTopStoriesHeader;
            draft.blockGroupPosts = c.blockGroupPosts;
            draft.blockPymk = c.blockPymk;
            draft.blockMarketplaceAds = c.blockMarketplaceAds;
            draft.blockProfileSponsored = c.blockProfileSponsored;
            draft.blockSearchSponsored = c.blockSearchSponsored;
            draft.blockReelsAds = c.blockReelsAds;
            draft.autoBackup = c.autoBackup;
            draft.setKeywordFilters(c.keywordFilters);
            syncUiFromDraft.run();
        }));

        btnRescan.setOnClickListener(v -> {
            if (onRescanRequested != null) onRescanRequested.run();
            Toast.makeText(activity, "DexKit cache cleared; rescanning...", Toast.LENGTH_SHORT).show();
        });

        btnReset.setOnClickListener(v -> {
            ModConfig def = configStore.resetDefaults();
            draft.applyBasicPreset();
            draft.autoBackup = def.autoBackup;
            draft.setKeywordFilters(def.keywordFilters);
            syncUiFromDraft.run();
            Toast.makeText(activity, "Reset to Basic Block defaults", Toast.LENGTH_SHORT).show();
        });

        btnRestart.setOnClickListener(v -> {
            collectDraftFromUi.run();
            configStore.saveSync(draft);
            mainDialog.dismiss();
            restartFacebook(activity);
        });

        mainDialog.show();
    }

    private void showExportJsonDialog(Context ctx, Activity activity, String json) {
        EditText viewer = new EditText(ctx);
        viewer.setText(json);
        viewer.setTextColor(COLOR_TEXT_PRIMARY);
        viewer.setBackgroundColor(COLOR_BG_SURFACE);
        viewer.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
        viewer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        viewer.setTypeface(Typeface.MONOSPACE);
        viewer.setKeyListener(null);
        viewer.setTextIsSelectable(true);

        new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Exported: Documents/FBClean/config.json")
                .setView(viewer)
                .setPositiveButton("Copy JSON", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("FBClean Config", json));
                        Toast.makeText(activity, "JSON copied to clipboard", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private interface ImportCallback {
        void onImported(ModConfig cfg);
    }

    private void showImportJsonDialog(Context ctx, Activity activity, ImportCallback cb) {
        EditText input = new EditText(ctx);
        input.setHint("Paste config.json content here");
        input.setHintTextColor(COLOR_TEXT_SECONDARY);
        input.setTextColor(COLOR_TEXT_PRIMARY);
        input.setBackgroundColor(COLOR_BG_SURFACE);
        input.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
        input.setMinLines(6);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        input.setTypeface(Typeface.MONOSPACE);

        new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Import Config JSON")
                .setView(input)
                .setPositiveButton("Import", (d, w) -> {
                    try {
                        ModConfig cfg = configStore.importJson(input.getText().toString());
                        cb.onImported(cfg);
                        Toast.makeText(activity, "Config imported & saved!", Toast.LENGTH_SHORT).show();
                    } catch (Throwable t) {
                        Toast.makeText(activity, "Invalid JSON: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void restartFacebook(Activity activity) {
        try {
            Intent launch = activity.getPackageManager().getLaunchIntentForPackage(activity.getPackageName());
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                activity.startActivity(launch);
            }
        } catch (Throwable ignored) {
        }
        Process.killProcess(Process.myPid());
    }

    private static void addSectionHeader(Context ctx, LinearLayout parent, String title) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(COLOR_ACCENT_BLUE);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setPadding(0, dp(ctx, 14), 0, dp(ctx, 4));
        parent.addView(tv);
    }

    private static Switch addSwitch(Context ctx, LinearLayout parent, String label, boolean checked) {
        Switch sw = new Switch(ctx);
        sw.setText(label);
        sw.setTextColor(COLOR_TEXT_PRIMARY);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sw.setChecked(checked);
        sw.setPadding(dp(ctx, 2), dp(ctx, 6), dp(ctx, 2), dp(ctx, 6));
        parent.addView(sw);
        return sw;
    }

    private static Button makeStyledButton(Context ctx, String text, int bgColor) {
        Button btn = new Button(ctx);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setMinHeight(dp(ctx, 38));
        btn.setMinimumHeight(dp(ctx, 38));
        btn.setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6));
        btn.setBackground(roundedRect(ctx, bgColor, 8));
        return btn;
    }

    private static GradientDrawable roundedRect(Context ctx, int fillColor, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    private static LinearLayout.LayoutParams weightedLp(Context ctx, int leftDp, int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(ctx, leftDp);
        lp.rightMargin = dp(ctx, rightDp);
        return lp;
    }

    private static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }

    private static String joinCsv(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static List<String> splitCsv(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }
}
