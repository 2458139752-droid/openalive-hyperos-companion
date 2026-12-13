package dev.caicai.openalive.hyperos;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;
import android.util.Log;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * HyperOS AOD bridge for OpenAlive (org.aliveclean), written from scratch.
 *
 * The lock-screen -> launcher transition already works on the target device;
 * only the AOD segment is missing. This module therefore only:
 *  1. makes HyperOS treat the OpenAlive wallpaper as an ambient / super-
 *     wallpaper style so the native full-screen AOD host keeps the wallpaper
 *     visible instead of painting black over it, and
 *  2. forwards HyperOS doze/keyguard state to the wallpaper engine through
 *     OpenAlive's existing scene broadcast (0=AOD, 1=lock, 2=launcher).
 *
 * Every hook is existence-checked and wrapped; a missing class or method
 * degrades silently to the previous behaviour. Nothing here writes global
 * settings, and all style overrides are gated on OpenAlive actually owning
 * the current system or lock wallpaper.
 *
 * v1.1: hide the stock AOD clock/date/battery overlay with a generic
 * view-tree scan (alpha=0), and make style recognition independent of the
 * user's follow-lock-screen vs custom AOD style choice.
 * v1.3: during doze/screen-off also hide the lock-screen clock shown at
 * the top of the AOD surface (it has no AOD ancestor in SystemUI, so the
 * old ancestor requirement spared it); restore alpha on wake/unlock.
 * v1.5: back to v1.3 behaviour. v1.4 gated style overrides to
 * doze/screen-off/keyguard only (to stop the home wallpaper being
 * replaced by the lock wallpaper), but on the target device repeated
 * lock/unlock then stuttered and hung after a couple of cycles, while
 * v1.3 was smooth. The user chose smoothness: overrides are again
 * always-on while OpenAlive owns the wallpaper, accepting that HyperOS
 * may sync the lock wallpaper onto the home screen. Also, clock hiding
 * now starts the moment the lock->AOD transition begins (immediate scan
 * plus a short fast-scan burst) so the stock clock never pops in
 * mid-transition; final AOD state remains no stock clock, as in v1.3.
 * v1.6: same for the wake direction. On SCREEN_ON / doze exit the hidden
 * clock views stay hidden for ~800ms (fast-scan burst continues) so the
 * stock clock does not jump out ahead of the wake animation, then fade
 * back in over ~200ms. Unlocking to the launcher restores immediately.
 * v1.7: rapid screen on/off cycling could still hang. Suspected cause:
 * every burst round walked every window's whole view tree on the SystemUI
 * main thread, layout listeners queued more full scans, and repeated
 * state signals restarted bursts/restore tasks. Now burst rounds mostly
 * re-check the cached clock views, full scans happen on the first round
 * of a transition (or when the cache is empty/stale), all scan requests
 * coalesce into one queued task, bursts are round-capped and end early
 * after two no-new-hidden rounds, and intervals are relaxed
 * (400ms burst / 200ms layout debounce).
 * v2.7: restore v1.7 behaviour after the v2.6 full rollback (a
 * misunderstanding): AOD bridge + hidden stock clock/battery +
 * coherent lock->AOD animation (animate=true). Lock-screen/AOD
 * notifications are fully stock: no stack overlay, no native-row
 * transform/hide, no icon row. Lock->launcher untouched.
 * v2.8: animation polish. Stock clock AND top-right battery are hidden
 * synchronously at screen-off/doze-request time (before the scene
 * broadcast), from a cache pre-warmed while the lock screen is awake,
 * so the battery no longer lingers ~2s into the transition. Burst
 * rounds follow early checkpoints (cached-only, cheap) with a second
 * full scan mid-transition to catch rebuilt battery/clock views.
 * Wake restore fades in with a soft ease-out; a transition generation
 * counter stops stale restore tasks during rapid on/off cycling;
 * per-view hide logging is throttled to keep the main thread free
 * for the animation. Notifications untouched, no stack.
 */
public final class HyperOsAodHooks implements IXposedHookLoadPackage {
    private static final String TAG = "OpenAliveHyperOS";
    private static final String TARGET_PKG = "org.aliveclean";
    private static final String SCENE_ACTION = "org.aliveclean.SCENE";

    private static volatile Context appContext;
    private static volatile boolean receiverRegistered;
    private static volatile int lastMode = -1;
    private static volatile long lastModeAt;
    private static volatile boolean oursCache;
    private static volatile long oursCacheAt;
    private static volatile String processPkg = "";
    private static volatile boolean screenOff;
    private static volatile boolean dozeActive;
    // v1.5: end of the fast clock-scan burst at transition start.
    private static volatile long transitionBurstUntil;
    // v1.6: wake-transition hold. While true (screen on, doze exited, but
    // the wake animation is still running) clock views stay hidden and the
    // fast-scan burst keeps running; restore happens after the delay.
    private static volatile boolean wakeHoldActive;
    private static volatile long wakeHoldUntil;
    private static final long WAKE_HOLD_MS = 750;
    private static final long WAKE_FADE_MS = 320;
    // v2.8: transition generation; stale delayed restores check it.
    private static volatile int transitionGen;
    private static volatile int pendingRestoreGen = -1;
    private static volatile long screenOffAt;
    private static volatile long lastPrewarmAt;
    private static volatile int hideLogBudget;
    private static final Runnable delayedRestore = new Runnable() {
        @Override public void run() {
            try {
                if (pendingRestoreGen != transitionGen) {
                    log("stale restore dropped gen=" + pendingRestoreGen
                            + " current=" + transitionGen);
                    return;
                }
                if (screenOff || dozeActive) {
                    // Re-locked during the hold; setDozeActive(true) normally
                    // cancels us, this is just a belt-and-braces check.
                    wakeHoldActive = false;
                    log("restore cancelled by screen off (delayed restore fired while dozing)");
                    return;
                }
                wakeHoldActive = false;
                cancelPendingScan("wake_delay");
                stopClockGuard();
                restoreHidden("wake_delay", true);
                log("clock restored after delay");
            } catch (Throwable t) {
                log("delayed restore failed: " + t);
            }
        }
    };
    private static volatile long lastZeroDumpAt;
    private static volatile int scanCandidates;
    private static volatile int scanHiddenNew;
    private static volatile boolean windowScanLogged;
    private static final java.util.Map<View, Boolean> trackedRoots =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Boolean>());
    private static final java.util.Map<View, Float> hiddenViews =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Float>());
    private static final java.util.Map<View, Boolean> hiddenClickable =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Boolean>());
    private static final java.util.Map<View, Boolean> hiddenFocusable =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Boolean>());
    // Original alpha of views currently fading back in, so re-hiding one
    // mid-fade does not capture a partial alpha as its "original".
    private static final java.util.Map<View, Float> fadingViews =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Float>());
    private static final java.util.Set<String> settingsLogged =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static final java.util.Set<String> styleOverrideLogged =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static Handler mainHandler;
    // v1.7 scan-load reduction. Confirmed clock views are cached so burst
    // rounds only re-check those (system may restore their alpha) instead
    // of walking every window's whole tree on the main thread each round.
    private static final java.util.Map<View, Boolean> confirmedClockViews =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Boolean>());
    // v2.8: top-right stock battery views, tracked separately so the
    // screen-off path can hide them synchronously and log the timing.
    private static final java.util.Map<View, Boolean> confirmedBatteryViews =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Boolean>());
    // v2.8 burst checkpoints (ms after transition start): dense early
    // to catch the AOD window/battery view being rebuilt, then sparse.
    // Rounds are cached-only except round 0 and the mid checkpoint.
    private static final long[] BURST_CHECKPOINTS_MS = {0, 90, 200, 380, 700, 1150};
    private static final long GUARD_INTERVAL_MS = 3000;
    private static final int BURST_MAX_ROUNDS = BURST_CHECKPOINTS_MS.length;
    private static volatile long burstStartAt;
    private static volatile int burstRounds;
    private static volatile int burstZeroStreak;
    private static volatile boolean burstActive;
    private static volatile boolean guardScheduled;
    private static volatile long lastFullScanAt;
    private static volatile long lastScanLogAt;
    // Coalesced scan request: many signals (layout, focus, resume, guard)
    // collapse into one queued task; only the latest reason is kept and a
    // full scan request is never downgraded by a later cached-only one.
    private static volatile String pendingScanWhy;
    private static volatile boolean pendingScanFull;
    private static final Runnable pendingScan = new Runnable() {
        @Override public void run() {
            String why = pendingScanWhy;
            boolean full = pendingScanFull;
            pendingScanWhy = null;
            pendingScanFull = false;
            if (why == null) return;
            if (!screenOff && !dozeActive && !wakeHoldActive) return;
            scanAllWindows(why, full);
        }
    };
    private static final Runnable clockGuard = new Runnable() {
        @Override public void run() {
            guardScheduled = false;
            try {
                if (!screenOff && !dozeActive && !wakeHoldActive) {
                    endBurst("state_off");
                    return;
                }
                long now = SystemClock.uptimeMillis();
                boolean inBurst = burstActive
                        && now < transitionBurstUntil
                        && burstRounds < BURST_MAX_ROUNDS;
                // Round 0 and the ~700ms checkpoint do a full tree scan
                // (the AOD window and its battery view are often rebuilt
                // mid-transition); other rounds only re-check cached
                // clock/battery views, which is cheap enough to run
                // between animation frames. Guard rounds outside a burst
                // re-check cache, full scan at most every 15s.
                boolean full = inBurst ? (burstRounds == 0 || burstRounds == 4)
                        : now - lastFullScanAt > 15000;
                int hiddenNew = scanAllWindows("guard", full);
                long delay = GUARD_INTERVAL_MS;
                if (inBurst) {
                    burstRounds++;
                    if (hiddenNew == 0) burstZeroStreak++; else burstZeroStreak = 0;
                    // Never end the burst before the 380ms checkpoint:
                    // early zero rounds often just mean the AOD window
                    // has not been created yet.
                    boolean mayEnd = now - burstStartAt >= 380;
                    if ((mayEnd && burstZeroStreak >= 3)
                            || burstRounds >= BURST_MAX_ROUNDS) {
                        endBurst(burstRounds >= BURST_MAX_ROUNDS
                                ? "round_cap" : "zero_streak");
                    } else {
                        long nextAt = burstStartAt
                                + BURST_CHECKPOINTS_MS[burstRounds];
                        delay = Math.max(16, nextAt - SystemClock.uptimeMillis());
                    }
                }
                scheduleGuard(delay);
            } catch (Throwable t) {
                log("clock guard failed: " + t);
            }
        }
    };

    private static void scheduleGuard(long delayMs) {
        try {
            handler().removeCallbacks(clockGuard);
            guardScheduled = true;
            handler().postDelayed(clockGuard, delayMs);
        } catch (Throwable ignored) { guardScheduled = false; }
    }

    private static void endBurst(String why) {
        if (!burstActive) return;
        burstActive = false;
        log("clock burst end why=" + why + " rounds=" + burstRounds);
        burstRounds = 0;
        burstZeroStreak = 0;
    }

    /** Queue a scan, coalescing with any already-queued scan. */
    private static void scheduleScan(String why, boolean full, long delayMs) {
        try {
            pendingScanWhy = why;
            pendingScanFull = pendingScanFull || full;
            handler().removeCallbacks(pendingScan);
            if (delayMs <= 0) handler().post(pendingScan);
            else handler().postDelayed(pendingScan, delayMs);
        } catch (Throwable ignored) {}
    }

    private static void cancelPendingScan(String why) {
        try {
            if (pendingScanWhy != null) {
                log("pending scan cancelled why=" + why + " was=" + pendingScanWhy);
            }
            pendingScanWhy = null;
            pendingScanFull = false;
            handler().removeCallbacks(pendingScan);
        } catch (Throwable ignored) {}
    }

    private static void log(String msg) {
        try { XposedBridge.log(TAG + ": " + msg); } catch (Throwable ignored) {}
        try { Log.i(TAG, msg); } catch (Throwable ignored) {}
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p) {
        try {
            String pkg = p.packageName;
            processPkg = pkg;
            log("module loaded v2.8 in " + pkg + " process=" + p.processName);
            if (p.processName != null && !p.processName.equals(pkg)) {
                log("skip sub-process " + p.processName);
                return;
            }
            if ("android".equals(pkg)) {
                hookAmbientCapability(p.classLoader, true);
            } else if ("com.android.systemui".equals(pkg)) {
                hookAmbientCapability(p.classLoader, false);
                captureContext(pkg);
                hookDozeState(p.classLoader);
                hookFullAodStyle(p.classLoader);
                hookAodPanel(p.classLoader);
                hookClockHiding();
                hookSettingsStyleReads();
            } else if ("com.miui.aod".equals(pkg)) {
                captureContext(pkg);
                hookFullAodStyle(p.classLoader);
                hookAodPanel(p.classLoader);
                hookClockHiding();
                hookSettingsStyleReads();
            }
        } catch (Throwable t) {
            log("handleLoadPackage failed for " + p.packageName + ": " + t);
        }
    }

    // ---- ambient capability (same idea as upstream, kept minimal) ----
    private void hookAmbientCapability(ClassLoader loader, boolean systemServer) {
        try {
            XposedHelpers.findAndHookMethod(WallpaperInfo.class, "supportsAmbientMode",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam call) {
                            try {
                                // Capability declaration for OpenAlive's own
                                // WallpaperInfo only; a different home
                                // wallpaper (static or another app) is not
                                // touched. WallpaperInfo carries no lock/home
                                // "which", so this cannot be narrowed further;
                                // it is a declaration, not a style override.
                                WallpaperInfo info = (WallpaperInfo) call.thisObject;
                                if (TARGET_PKG.equals(info.getPackageName())) call.setResult(true);
                            } catch (Throwable ignored) {}
                        }
                    });
            log("supportsAmbientMode hook installed");
        } catch (Throwable t) {
            log("supportsAmbientMode hook unavailable: " + t);
        }
        if (!systemServer) return;
        try {
            Class<?> base = XposedHelpers.findClassIfExists(
                    "com.android.server.pm.IPackageManagerBase", loader);
            if (base == null) { log("IPackageManagerBase not found, permission hook skipped"); return; }
            XposedHelpers.findAndHookMethod(base, "checkPermission",
                    String.class, String.class, int.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam call) {
                            try {
                                if ("android.permission.AMBIENT_WALLPAPER".equals(call.args[0])
                                        && TARGET_PKG.equals(call.args[1])) {
                                    call.setResult(PackageManager.PERMISSION_GRANTED);
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            log("AMBIENT_WALLPAPER permission hook installed");
        } catch (Throwable t) {
            log("permission hook unavailable: " + t);
        }
    }

    // ---- context capture + screen/keyguard broadcasts (fallback state) ----
    private void captureContext(final String pkg) {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam call) {
                    try {
                        if (appContext != null) return;
                        appContext = (Context) call.thisObject;
                        log("context captured in " + pkg);
                        try {
                            PowerManager pm = (PowerManager) appContext
                                    .getSystemService(Context.POWER_SERVICE);
                            screenOff = pm != null && !pm.isInteractive();
                        } catch (Throwable ignored) {}
                        log("initial state screenOff=" + screenOff);
                        registerScreenReceiver();
                        if (screenOff) setDozeActive(true, "initial_screen_off");
                    } catch (Throwable t) {
                        log("context capture failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("Application.onCreate hook unavailable: " + t);
        }
    }

    private void registerScreenReceiver() {
        if (receiverRegistered || appContext == null) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            appContext.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    try {
                        String a = intent.getAction();
                        boolean sysui = "com.android.systemui".equals(processPkg);
                        if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                            screenOff = true;
                            screenOffAt = SystemClock.uptimeMillis();
                            // v2.8: hide clock+battery synchronously
                            // BEFORE the scene broadcast starts the
                            // Alive transition, so nothing lingers.
                            setDozeActive(true, "screen_off");
                            if (sysui) sendScene(0, 1, "screen_off");
                        } else if (Intent.ACTION_SCREEN_ON.equals(a)) {
                            screenOff = false;
                            setDozeActive(false, "screen_on");
                            if (sysui && isKeyguardLocked()) sendScene(1, 2, "screen_on_locked");
                            schedulePrewarm(1400);
                        } else if (Intent.ACTION_USER_PRESENT.equals(a)) {
                            screenOff = false;
                            setDozeActive(false, "user_present");
                            if (sysui) sendScene(2, 3, "user_present");
                        }
                    } catch (Throwable t) {
                        log("screen receiver failed: " + t);
                    }
                }
            }, f);
            receiverRegistered = true;
            log("screen receiver registered");
        } catch (Throwable t) {
            log("screen receiver unavailable: " + t);
        }
    }

    private static boolean isKeyguardLocked() {
        try {
            if (appContext == null) return true;
            KeyguardManager km = (KeyguardManager) appContext.getSystemService(Context.KEYGUARD_SERVICE);
            return km == null || km.isKeyguardLocked();
        } catch (Throwable t) {
            return true;
        }
    }

    /** True only while OpenAlive owns the system or lock wallpaper. Cached 2s. */
    private static boolean isOurs() {
        long now = SystemClock.uptimeMillis();
        if (now - oursCacheAt < 5000) return oursCache; // v2.8: ownership cannot flip mid-transition
        boolean ours = false;
        try {
            Context ctx = appContext;
            if (ctx != null) {
                WallpaperManager wm = WallpaperManager.getInstance(ctx);
                WallpaperInfo info = wm.getWallpaperInfo();
                if (info != null && TARGET_PKG.equals(info.getPackageName())) ours = true;
                if (!ours) {
                    // FLAG_LOCK = 2; hidden overload on some builds.
                    try {
                        Object lock = wm.getClass().getMethod("getWallpaperInfo", int.class)
                                .invoke(wm, 2);
                        if (lock instanceof WallpaperInfo
                                && TARGET_PKG.equals(((WallpaperInfo) lock).getPackageName())) {
                            ours = true;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        oursCache = ours;
        oursCacheAt = now;
        return ours;
    }


    private static void sendScene(int mode, int phase, String why) {
        try {
            Context ctx = appContext;
            if (ctx == null) { log("scene " + mode + " dropped, no context (" + why + ")"); return; }
            if (!isOurs()) { log("scene " + mode + " skipped, wallpaper not ours (" + why + ")"); return; }
            long now = SystemClock.uptimeMillis();
            if (mode == lastMode && now - lastModeAt < 180) return; // dedupe bursts, stay responsive to rapid toggling
            lastMode = mode;
            lastModeAt = now;
            Intent intent = new Intent(SCENE_ACTION);
            intent.setPackage(TARGET_PKG);
            intent.putExtra("mode", mode);
            intent.putExtra("animate", true); // v1.7/v2.7: coherent animation kept
            intent.putExtra("time", now);
            intent.putExtra("phase", phase);
            ctx.sendBroadcast(intent);
            log("scene mode=" + mode + " phase=" + phase + " animate=true via " + why);
        } catch (Throwable t) {
            log("sendScene failed: " + t);
        }
    }

    // ---- HyperOS doze / keyguard state entries (all optional) ----
    private void hookDozeState(ClassLoader loader) {
        hookAll(loader, "com.android.systemui.doze.DozeWallpaperState", "transitionTo",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam call) {
                        try {
                            Object ambient = XposedHelpers.getObjectField(call.thisObject, "mIsAmbientMode");
                            if (Boolean.TRUE.equals(ambient)) {
                                setDozeActive(true, "DozeWallpaperState");
                                sendScene(0, 1, "DozeWallpaperState");
                            } else {
                                boolean locked = isKeyguardLocked();
                                setDozeActive(false, "DozeWallpaperState_exit");
                                if (locked) sendScene(1, 2, "DozeWallpaperState");
                            }
                        } catch (Throwable ignored) {}
                    }
                });
        hookAll(loader, "com.android.keyguard.doze.MiuiDozeService", "onDozingRequested",
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam call) {
                        try {
                            // v2.8: the doze request is the earliest
                            // signal; hide clock+battery right now,
                            // before HyperOS starts the transition.
                            if (call.args.length > 0 && Boolean.TRUE.equals(call.args[0])) {
                                if (screenOffAt == 0
                                        || SystemClock.uptimeMillis() - screenOffAt > 3000) {
                                    screenOffAt = SystemClock.uptimeMillis();
                                }
                                hideCachedSync("doze_request");
                            }
                        } catch (Throwable ignored) {}
                    }
                    @Override protected void afterHookedMethod(MethodHookParam call) {
                        try {
                            if (call.args.length > 0 && Boolean.TRUE.equals(call.args[0])) {
                                setDozeActive(true, "MiuiDozeService.onDozingRequested");
                                sendScene(0, 1, "MiuiDozeService.onDozingRequested");
                            } else {
                                boolean locked = isKeyguardLocked();
                                setDozeActive(false, "MiuiDozeService.onDozingRequested_exit");
                                if (locked) {
                                    sendScene(1, 2, "MiuiDozeService.onDozingRequested");
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
        hookAll(loader, "com.android.keyguard.doze.MiuiDozeService", "notifyKeyguardGoingAway",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam call) {
                        screenOff = false;
                        setDozeActive(false, "notifyKeyguardGoingAway");
                        sendScene(2, 3, "notifyKeyguardGoingAway");
                    }
                });
        hookAll(loader, "com.android.keyguard.doze.MiuiDozeService", "notifyKeyguardState",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam call) {
                        try {
                            log("notifyKeyguardState args="
                                    + java.util.Arrays.toString(call.args));
                        } catch (Throwable ignored) {}
                    }
                });
    }

    // ---- full-screen AOD style recognition ----
    // v1.1: do not depend on the user's AOD style choice (follow lock screen
    // vs custom). While OpenAlive owns the wallpaper, every style check we
    // can find must answer "super wallpaper / full-screen AOD", whatever
    // setting the user picked. Boolean results become true; numeric results
    // (style ids / enable flags) become 1 when they were 0. String results
    // are only logged, never guessed.
    private XC_MethodHook makeStyleHook(final String label) {
        return new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam call) {
                try {
                    if (!isOurs()) return;
                    Object r = call.getResult();
                    if (r instanceof Boolean) {
                        if (!Boolean.TRUE.equals(r)) {
                            call.setResult(true);
                            logStyleOverride(label, r, true);
                        }
                    } else if (r instanceof Number) {
                        if (((Number) r).longValue() == 0L) {
                            call.setResult(Integer.valueOf(1));
                            logStyleOverride(label, r, 1);
                        }
                    } else if (r != null) {
                        logStyleOverride(label, r, "(kept)");
                    }
                } catch (Throwable ignored) {}
            }
        };
    }

    private static void logStyleOverride(String label, Object orig, Object now) {
        String key = label + "|" + orig + "->" + now;
        if (styleOverrideLogged.add(key)) {
            log("style override " + label + " orig=" + orig + " now=" + now);
        }
    }

    private void hookFullAodStyle(ClassLoader loader) {
        String[] utilsClasses = {
                "com.miui.aod.Utils",
                "com.android.keyguard.Utils",
                "com.miui.keyguard.Utils",
        };
        String[] utilsMethods = {
                "isUsingSuperWallpaperStyle", "isFullAodSupport",
                "isSuperWallpaperStyle", "isAodSuperWallpaper",
                "isFullScreenAod", "isFullAod",
        };
        for (String c : utilsClasses) {
            for (String m : utilsMethods) hookAll(loader, c, m, makeStyleHook(c + "#" + m));
        }
        String[] observerClasses = {
                "com.android.keyguard.KeyguardCommonSettingObserver",
                "com.miui.keyguard.KeyguardCommonSettingObserver",
                "com.android.systemui.keyguard.KeyguardCommonSettingObserver",
                "com.miui.aod.KeyguardCommonSettingObserver",
        };
        for (String c : observerClasses) {
            hookAll(loader, c, "getAodUsingSuperWallpaperStyle",
                    makeStyleHook(c + "#getAodUsingSuperWallpaperStyle"));
            hookAll(loader, c, "isAodUsingSuperWallpaperStyle",
                    makeStyleHook(c + "#isAodUsingSuperWallpaperStyle"));
        }
        String[] wallpaperUtilsClasses = {
                "com.android.keyguard.WallPaperUtils",
                "com.miui.keyguard.WallPaperUtils",
                "com.android.systemui.keyguard.WallPaperUtils",
                "com.miui.aod.WallPaperUtils",
                "com.miui.aod.utils.WallPaperUtils",
        };
        for (String c : wallpaperUtilsClasses) {
            hookAll(loader, c, "isWallpaperSupportsAmbientMode",
                    makeStyleHook(c + "#isWallpaperSupportsAmbientMode"));
        }
        hookAll(loader, "com.android.keyguard.fullaod.MiuiFullAodManager", "fullAodEnable",
                makeStyleHook("MiuiFullAodManager#fullAodEnable"));
        hookAll(loader, "com.android.keyguard.fullaod.MiuiFullAodManager", "updateSettings",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam call) {
                        try {
                            if (isOurs()) raiseFullAodFlags(call.thisObject);
                        } catch (Throwable ignored) {}
                    }
                });
    }

    /** Raise every boolean field that looks like a full/super AOD enable flag. */
    private static void raiseFullAodFlags(Object target) {
        try {
            Class<?> c = target.getClass();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    try {
                        if (f.getType() != boolean.class) continue;
                        String n = f.getName().toLowerCase(java.util.Locale.ROOT);
                        if (!(n.contains("full") || n.contains("super") || n.contains("aod"))) continue;
                        if (n.contains("disable") || n.contains("hide") || n.contains("off")) continue;
                        f.setAccessible(true);
                        if (!f.getBoolean(target)) {
                            f.setBoolean(target, true);
                            log("MiuiFullAodManager flag raised: " + f.getName());
                        }
                    } catch (Throwable ignored) {}
                }
                c = c.getSuperclass();
            }
        } catch (Throwable t) {
            log("raiseFullAodFlags failed: " + t);
        }
    }

    // ---- Settings style keys: log them, force enable-style keys on ----
    // The follow-lock-screen vs custom choice is likely read from Settings.
    // We log every AOD/doze style key read (once per key+value) so the exact
    // key shows up in the user's log, and we force keys that clearly mean
    // "super wallpaper / full screen enabled" to 1 while ours. Unknown
    // style-id keys are NOT guessed: forcing the wrong id could break the
    // mode that currently works.
    private void hookSettingsStyleReads() {
        XC_MethodHook intHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam call) {
                try {
                    if (call.args.length < 2 || !(call.args[1] instanceof String)) return;
                    String key = (String) call.args[1];
                    String k = key.toLowerCase(java.util.Locale.ROOT);
                    if (!isStyleKey(k)) return;
                    Object r = call.getResult();
                    if (settingsLogged.add("int|" + key + "=" + r)) {
                        log("settings read int " + key + "=" + r + " ours=" + isOurs());
                    }
                    if (isOurs() && (k.contains("super") || k.contains("full"))
                            && r instanceof Number && ((Number) r).intValue() == 0) {
                        call.setResult(Integer.valueOf(1));
                        log("settings override int " + key + " 0->1");
                    }
                } catch (Throwable ignored) {}
            }
        };
        XC_MethodHook strHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam call) {
                try {
                    if (call.args.length < 2 || !(call.args[1] instanceof String)) return;
                    String key = (String) call.args[1];
                    if (!isStyleKey(key.toLowerCase(java.util.Locale.ROOT))) return;
                    Object r = call.getResult();
                    if (settingsLogged.add("str|" + key + "=" + r)) {
                        log("settings read str " + key + "=" + r + " ours=" + isOurs());
                    }
                } catch (Throwable ignored) {}
            }
        };
        try {
            XposedHelpers.findAndHookMethod(Settings.Secure.class, "getInt",
                    android.content.ContentResolver.class, String.class, int.class, intHook);
            XposedHelpers.findAndHookMethod(Settings.Global.class, "getInt",
                    android.content.ContentResolver.class, String.class, int.class, intHook);
            XposedHelpers.findAndHookMethod(Settings.System.class, "getInt",
                    android.content.ContentResolver.class, String.class, int.class, intHook);
            XposedHelpers.findAndHookMethod(Settings.Secure.class, "getString",
                    android.content.ContentResolver.class, String.class, strHook);
            XposedHelpers.findAndHookMethod(Settings.Global.class, "getString",
                    android.content.ContentResolver.class, String.class, strHook);
            XposedHelpers.findAndHookMethod(Settings.System.class, "getString",
                    android.content.ContentResolver.class, String.class, strHook);
            log("settings style-read hooks installed in " + processPkg);
        } catch (Throwable t) {
            log("settings style-read hooks unavailable: " + t);
        }
    }

    private static boolean isStyleKey(String k) {
        return (k.contains("aod") || k.contains("doze") || k.contains("ambient"))
                && (k.contains("style") || k.contains("super") || k.contains("full")
                || k.contains("mode") || k.contains("wallpaper") || k.contains("lock"));
    }

    // ---- AOD panel must not paint black over our wallpaper ----
    private void hookAodPanel(ClassLoader loader) {
        String[] panelClasses = {
                "com.miui.aod.AODView",
                "com.miui.aod.view.AODView",
                "com.miui.aod.ui.AODView",
        };
        for (String c : panelClasses) {
            hookAll(loader, c, "disableShowWallpaper", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam call) {
                    try {
                        if (isOurs()) {
                            call.setResult(null);
                            log("disableShowWallpaper suppressed for OpenAlive");
                        }
                    } catch (Throwable ignored) {}
                }
            });
        }
    }

    // ---- hide the stock HyperOS AOD clock/date/battery overlay ----
    // Generic view-tree scan, no guessed class names. Hidden with alpha=0
    // (not GONE) so layout does not jump and the wallpaper keeps its size.
    // Only while OpenAlive owns the wallpaper. v1.3: in SystemUI the old
    // AOD-ancestor requirement spared the lock-screen clock, which doze
    // still draws at the top of the AOD surface. So while doze/screen-off
    // is active, clock/date views are hidden even without an AOD ancestor;
    // on wake/unlock every hidden view's alpha is restored, so the normal
    // lock screen is unaffected. In com.miui.aod the whole process is the
    // AOD surface, so rules are wider there.
    private void hookClockHiding() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam call) {
                    try {
                        Activity a = (Activity) call.thisObject;
                        if (a.getWindow() != null) trackRoot(a.getWindow().getDecorView());
                        if ("com.miui.aod".equals(processPkg)) {
                            // AOD activity resumed: treat as AOD showing even if
                            // the screen-off broadcast was missed.
                            screenOff = true;
                            setDozeActive(true, "aod_activity_resume");
                        } else if (screenOff || dozeActive || wakeHoldActive) {
                            scheduleScan("activity_resume", false, 0);
                        } else {
                            // Awake lock screen: pre-cache clock/battery
                            // views (no hiding) so the next screen-off
                            // can hide them synchronously.
                            schedulePrewarm(400);
                        }
                    } catch (Throwable t) {
                        log("clock hide onResume failed: " + t);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onWindowFocusChanged",
                    boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam call) {
                            try {
                                if (!Boolean.TRUE.equals(call.args[0])) return;
                                Activity a = (Activity) call.thisObject;
                                if (a.getWindow() != null) trackRoot(a.getWindow().getDecorView());
                                if (screenOff || dozeActive || wakeHoldActive) scheduleScan("window_focus", false, 0);
                            } catch (Throwable ignored) {}
                        }
                    });
            log("clock-hide activity hooks installed in " + processPkg);
        } catch (Throwable t) {
            log("clock-hide hooks unavailable: " + t);
        }
    }

    private static Handler handler() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    private static void startClockGuard() {
        // Single queue: never stack multiple guard chains.
        try {
            handler().removeCallbacks(clockGuard);
            guardScheduled = true;
            handler().post(clockGuard);
        } catch (Throwable ignored) { guardScheduled = false; }
    }

    private static void stopClockGuard() {
        try {
            handler().removeCallbacks(clockGuard);
            guardScheduled = false;
        } catch (Throwable ignored) {}
        endBurst("guard_stopped");
    }

    /**
     * Single entry for doze/screen-off state used by clock hiding.
     * Entering: start the guard scan (which now also covers the lock-screen
     * clock). Leaving (wake/unlock/doze exit): stop and restore every
     * hidden view immediately so the lock screen shows its clock again.
     */
    private static void setDozeActive(boolean active, String why) {
        try {
            boolean changed = dozeActive != active;
            dozeActive = active;
            if (changed) log("doze " + (active ? "on" : "off") + " for clock-hide via " + why);
            if (active) {
                transitionGen++;
                // v2.8: synchronous cached hide first (battery included),
                // before any scan round or scene animation frame.
                hideCachedSync(why);
                // Re-locking during the wake hold cancels the pending
                // restore so the clock cannot flash back in.
                boolean wasWakeHold = wakeHoldActive;
                if (wakeHoldActive) {
                    wakeHoldActive = false;
                    try { handler().removeCallbacks(delayedRestore); } catch (Throwable ignored) {}
                    log("restore cancelled by screen off via " + why);
                }
                if (!changed && !wasWakeHold && burstActive) {
                    // Same-direction repeat signal (SCREEN_OFF +
                    // onDozingRequested + transitionTo often fire together,
                    // and rapid cycling multiplies them): do not restart
                    // the burst or queue another scan chain.
                    return;
                }
                cancelPendingScan("doze_on");
                burstActive = true;
                burstRounds = 0;
                burstZeroStreak = 0;
                burstStartAt = SystemClock.uptimeMillis();
                transitionBurstUntil = burstStartAt
                        + BURST_CHECKPOINTS_MS[BURST_MAX_ROUNDS - 1] + 250;
                log("clock burst start via " + why);
                startClockGuard();
            } else if ("user_present".equals(why)
                    || "notifyKeyguardGoingAway".equals(why)) {
                transitionGen++;
                // Already unlocked to the launcher: the lock clock is not
                // on screen, so restore immediately (no hold, no fade
                // delay) to keep unlocking snappy.
                if (wakeHoldActive) {
                    wakeHoldActive = false;
                    try { handler().removeCallbacks(delayedRestore); } catch (Throwable ignored) {}
                }
                cancelPendingScan(why);
                stopClockGuard();
                restoreHidden(why);
            } else {
                // Wake to the lock screen: hold the clock hidden through
                // the wake animation instead of restoring it instantly,
                // which made it jump out ahead of the wallpaper. Keep the
                // fast-scan burst running during the hold, then fade in.
                boolean anyHidden;
                synchronized (hiddenViews) { anyHidden = !hiddenViews.isEmpty(); }
                if (!anyHidden && !wakeHoldActive) {
                    stopClockGuard();
                    return;
                }
                if (!wakeHoldActive) {
                    transitionGen++;
                    pendingRestoreGen = transitionGen;
                    wakeHoldActive = true;
                    wakeHoldUntil = SystemClock.uptimeMillis() + WAKE_HOLD_MS;
                    transitionBurstUntil = wakeHoldUntil + 100;
                    burstActive = true;
                    burstRounds = 0;
                    burstZeroStreak = 0;
                    burstStartAt = SystemClock.uptimeMillis();
                    cancelPendingScan("wake_hold");
                    log("wake transition hold via " + why + " holdMs=" + WAKE_HOLD_MS);
                    startClockGuard();
                    handler().removeCallbacks(delayedRestore);
                    handler().postDelayed(delayedRestore, WAKE_HOLD_MS);
                }
                // Repeated doze-exit signals during the hold keep the
                // original deadline instead of extending it.
            }
        } catch (Throwable t) {
            log("setDozeActive failed: " + t);
        }
    }

    private static void trackRoot(final View root) {
        if (root == null) return;
        synchronized (trackedRoots) {
            if (trackedRoots.containsKey(root)) return;
            trackedRoots.put(root, Boolean.TRUE);
        }
        try {
            root.getViewTreeObserver().addOnGlobalLayoutListener(
                    new ViewTreeObserver.OnGlobalLayoutListener() {
                        private long lastScan;
                        @Override public void onGlobalLayout() {
                            try {
                                if (!screenOff && !dozeActive && !wakeHoldActive) return;
                                long now = SystemClock.uptimeMillis();
                                long minGap = now < transitionBurstUntil ? 120 : 600;
                                if (now - lastScan < minGap) return;
                                lastScan = now;
                                // Coalesced cached-only re-check; layout
                                // storms no longer queue full tree walks.
                                scheduleScan("layout", false, 16); // coalesce a frame of layout storms
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable ignored) {}
    }

    /** Returns hiddenNew count for burst early-exit accounting. */
    private static int scanAllWindows(String why, boolean full) {
        try {
            if (!isOurs()) {
                restoreHidden("wallpaper_not_ours");
                return 0;
            }
            if (!full) {
                int rechecked = recheckCachedClockViews();
                if (rechecked >= 0) return rechecked;
                // Cache empty/stale: fall through to a full scan.
                full = true;
            }
            lastFullScanAt = SystemClock.uptimeMillis();
            hideLogBudget = 3; // v2.8: per-view logs are main-thread work
            java.util.List<View> roots = collectRoots();
            scanCandidates = 0;
            scanHiddenNew = 0;
            for (View root : roots) {
                trackRoot(root);
                scanRoot(root, why);
            }
            int hiddenTotal;
            synchronized (hiddenViews) { hiddenTotal = hiddenViews.size(); }
            // Log throttle: full scans only, and at most one line per
            // second unless something new was hidden.
            long nowLog = SystemClock.uptimeMillis();
            if (scanHiddenNew > 0 || nowLog - lastScanLogAt > 1000) {
                lastScanLogAt = nowLog;
                log("clock scan why=" + why + " full=" + full + " roots=" + roots.size()
                        + " candidates=" + scanCandidates
                        + " hiddenNew=" + scanHiddenNew
                        + " hiddenTotal=" + hiddenTotal
                        + " doze=" + dozeActive + " screenOff=" + screenOff
                        + " wakeHold=" + wakeHoldActive);
            }
            if (hiddenTotal == 0 && (dozeActive || screenOff || wakeHoldActive)) {
                long now = SystemClock.uptimeMillis();
                if (now - lastZeroDumpAt > 30000) {
                    lastZeroDumpAt = now;
                    log("clock scan 0 hits, dumping view trees for diagnosis");
                    int dumped = 0;
                    for (View root : roots) {
                        if (dumped++ >= 3) break;
                        dumpTree(root);
                    }
                }
            }
            return scanHiddenNew;
        } catch (Throwable t) {
            log("scanAllWindows failed: " + t);
            return 0;
        }
    }

    /**
     * Cheap burst round: only re-check confirmed clock views in case the
     * system restored their alpha. Returns re-hidden count, or -1 when the
     * cache is empty/stale and a full scan is needed.
     */
    private static int recheckCachedClockViews() {
        java.util.List<View> cached;
        synchronized (confirmedClockViews) {
            if (confirmedClockViews.isEmpty()) return -1;
            cached = new java.util.ArrayList<View>(confirmedClockViews.keySet());
        }
        int alive = 0;
        int rehidden = 0;
        for (View v : cached) {
            try {
                if (!v.isAttachedToWindow()) {
                    confirmedClockViews.remove(v);
                    continue;
                }
                alive++;
                synchronized (hiddenViews) {
                    if (!hiddenViews.containsKey(v)) {
                        // Restored by a wake path but still a known clock
                        // view: re-hide without a tree walk.
                        try { v.animate().cancel(); } catch (Throwable ignored) {}
                        Float fadingOrig = fadingViews.remove(v);
                        hiddenViews.put(v, fadingOrig != null ? fadingOrig : v.getAlpha());
                        hiddenClickable.put(v, v.isClickable());
                        hiddenFocusable.put(v, v.isFocusable());
                        rehidden++;
                    }
                }
                if (v.getAlpha() != 0f) { v.setAlpha(0f); }
                v.setClickable(false);
                v.setFocusable(false);
            } catch (Throwable ignored) {}
        }
        if (alive == 0) return -1;
        return rehidden;
    }

    /**
     * v2.8: synchronously hide every cached clock/battery view. Called
     * at screen-off / doze-request time, before the scene broadcast, so
     * the top-right battery and stock clock never linger into the
     * transition. Cheap: iterates only confirmed views.
     */
    private static void hideCachedSync(String why) {
        try {
            if (!isOurs()) return;
            int batteryHiddenNow = 0;
            java.util.List<View> cached;
            synchronized (confirmedClockViews) {
                cached = new java.util.ArrayList<View>(confirmedClockViews.keySet());
            }
            for (View v : cached) {
                try {
                    if (!v.isAttachedToWindow()) continue;
                    boolean wasVisible = v.getAlpha() != 0f;
                    synchronized (hiddenViews) {
                        if (!hiddenViews.containsKey(v)) {
                            try { v.animate().cancel(); } catch (Throwable ignored) {}
                            Float fadingOrig = fadingViews.remove(v);
                            hiddenViews.put(v, fadingOrig != null ? fadingOrig : v.getAlpha());
                            hiddenClickable.put(v, v.isClickable());
                            hiddenFocusable.put(v, v.isFocusable());
                        }
                    }
                    if (wasVisible) {
                        v.setAlpha(0f);
                        if (confirmedBatteryViews.containsKey(v)) batteryHiddenNow++;
                    }
                    v.setClickable(false);
                    v.setFocusable(false);
                } catch (Throwable ignored) {}
            }
            if (batteryHiddenNow > 0) {
                long sinceOff = screenOffAt > 0
                        ? SystemClock.uptimeMillis() - screenOffAt : -1;
                log("battery hidden sync count=" + batteryHiddenNow
                        + " via " + why + " sinceScreenOffMs=" + sinceOff);
            }
        } catch (Throwable t) {
            log("hideCachedSync failed: " + t);
        }
    }

    private static final Runnable prewarmTask = new Runnable() {
        @Override public void run() { prewarmCache(); }
    };

    /** Queue a throttled awake-time cache pre-warm. */
    private static void schedulePrewarm(long delayMs) {
        try {
            if (SystemClock.uptimeMillis() - lastPrewarmAt < 5000) return;
            handler().removeCallbacks(prewarmTask);
            handler().postDelayed(prewarmTask, delayMs);
        } catch (Throwable ignored) {}
    }

    /**
     * v2.8: while the lock screen is awake, walk the trees once and
     * remember clock/battery views WITHOUT hiding them, so the first
     * screen-off after boot/reinstall can still hide synchronously.
     * Identification reuses the same keywords/text patterns; anything
     * ambiguous is left to the doze-time full scan.
     */
    private static void prewarmCache() {
        try {
            if (screenOff || dozeActive || wakeHoldActive) return;
            if (!isOurs()) return;
            lastPrewarmAt = SystemClock.uptimeMillis();
            int before;
            synchronized (confirmedClockViews) { before = confirmedClockViews.size(); }
            int[] budget = {2500};
            for (View root : collectRoots()) {
                trackRoot(root);
                prewarmView(root, 0, budget);
                if (budget[0] <= 0) break;
            }
            int after;
            synchronized (confirmedClockViews) { after = confirmedClockViews.size(); }
            int battery;
            synchronized (confirmedBatteryViews) { battery = confirmedBatteryViews.size(); }
            if (after != before) {
                log("prewarm cached clockViews=" + after + " batteryViews=" + battery);
            }
        } catch (Throwable t) {
            log("prewarm failed: " + t);
        }
    }

    private static void prewarmView(View v, int depth, int[] budget) {
        if (v == null || budget[0]-- <= 0) return;
        try {
            if (v instanceof SurfaceView || v instanceof TextureView) return;
            String simple = v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
            String idName = idEntryName(v).toLowerCase(java.util.Locale.ROOT);
            if (simple.contains("wallpaper") || idName.contains("wallpaper")
                    || simple.contains("notification") || idName.contains("notification")
                    || simple.contains("fingerprint") || idName.contains("fingerprint")) {
                return;
            }
            boolean batteryKw = simple.contains("battery") || idName.contains("battery");
            if (depth > 0 && batteryKw && !(v instanceof TextView)) {
                boolean ok = true;
                if (v instanceof ViewGroup) {
                    int[] count = {0};
                    ok = !hasProtectedDescendant((ViewGroup) v, count, 12) && count[0] <= 12;
                }
                if (ok) {
                    confirmedClockViews.put(v, Boolean.TRUE);
                    confirmedBatteryViews.put(v, Boolean.TRUE);
                    return;
                }
            }
            if (v instanceof TextView) {
                TextView tv = (TextView) v;
                CharSequence cs = tv.getText();
                String text = cs == null ? "" : cs.toString();
                float sp = textSizeSp(tv);
                boolean clockKw = simple.contains("clock") || idName.contains("clock")
                        || simple.contains("timeview") || simple.contains("dateview");
                if ((TIME_PAT.matcher(text).matches() && (sp >= 18f || clockKw))
                        || (DATE_PAT.matcher(text).matches() && text.length() <= 24
                                && (sp >= 12f || clockKw))) {
                    confirmedClockViews.put(v, Boolean.TRUE);
                    return;
                }
                if (PERCENT_PAT.matcher(text).matches()
                        && (batteryKw || (sp > 0f && sp <= 20f && isTopRight(v)))) {
                    confirmedClockViews.put(v, Boolean.TRUE);
                    confirmedBatteryViews.put(v, Boolean.TRUE);
                    return;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    prewarmView(g.getChildAt(i), depth + 1, budget);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void restoreHidden(String reason) {
        restoreHidden(reason, false);
    }

    private static void restoreHidden(final String reason, final boolean fade) {
        java.util.List<java.util.Map.Entry<View, Float>> snapshot;
        synchronized (hiddenViews) {
            if (hiddenViews.isEmpty()) return;
            snapshot = new java.util.ArrayList<java.util.Map.Entry<View, Float>>(
                    hiddenViews.entrySet());
            hiddenViews.clear();
        }
        int count = snapshot.size();
        for (java.util.Map.Entry<View, Float> e : snapshot) {
            try {
                final View v = e.getKey();
                final float orig = e.getValue();
                Boolean clickable = hiddenClickable.remove(v);
                if (clickable != null) v.setClickable(clickable);
                Boolean focusable = hiddenFocusable.remove(v);
                if (focusable != null) v.setFocusable(focusable);
                if (fade && orig > 0f) {
                    fadingViews.put(v, orig);
                    try {
                        v.animate().cancel();
                        v.setAlpha(0f);
                        v.animate().alpha(orig).setDuration(WAKE_FADE_MS)
                                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                                .withEndAction(new Runnable() {
                                    @Override public void run() {
                                        fadingViews.remove(v);
                                    }
                                }).start();
                    } catch (Throwable t) {
                        fadingViews.remove(v);
                        v.setAlpha(orig);
                    }
                } else {
                    try { v.animate().cancel(); } catch (Throwable ignored) {}
                    fadingViews.remove(v);
                    v.setAlpha(orig);
                }
            } catch (Throwable ignored) {}
        }
        log("restored count=" + count + " hidden views via " + reason
                + (fade ? " (fade)" : ""));
    }

    private static final java.util.regex.Pattern TIME_PAT =
            java.util.regex.Pattern.compile("^\\s*\\d{1,2}:\\d{2}(:\\d{2})?\\s*$");
    private static final java.util.regex.Pattern DATE_PAT =
            java.util.regex.Pattern.compile(".*(月.*日|星期|周[一二三四五六日天]|\\d{1,2}/\\d{1,2}|\\d{4}-\\d{1,2}-\\d{1,2}).*");
    private static final java.util.regex.Pattern PERCENT_PAT =
            java.util.regex.Pattern.compile("^\\s*\\d{1,3}%\\s*$");

    private static void scanRoot(View root, String why) {
        if (root == null || !isOurs()) return;
        if (!screenOff && !dozeActive && !wakeHoldActive) return; // awake: never touch lock clock
        int[] budget = {3000};
        scanView(root, 0, false, why, budget);
    }

    private static void scanView(View v, int depth, boolean aodAncestor, String why, int[] budget) {
        if (v == null || budget[0]-- <= 0) return;
        try {
            String cls = v.getClass().getName();
            String simple = v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
            String idName = idEntryName(v).toLowerCase(java.util.Locale.ROOT);
            boolean aodHere = aodAncestor || simple.contains("aod") || simple.contains("doze")
                    || simple.contains("ambient") || idName.contains("aod")
                    || idName.contains("doze");
            if (depth > 0 && shouldHide(v, simple, idName, aodHere)) {
                scanCandidates++;
                hideView(v, simple, idName, why);
                return; // children go with it
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    scanView(g.getChildAt(i), depth + 1, aodHere, why, budget);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean shouldHide(View v, String simple, String idName, boolean aodHere) {
        // Never touch wallpaper surfaces or anything wallpaper-named.
        if (v instanceof SurfaceView || v instanceof TextureView) return false;
        if (simple.contains("wallpaper") || idName.contains("wallpaper")) return false;
        // Never touch notifications, fingerprint/biometric or unlock UI.
        if (simple.contains("notification") || idName.contains("notification")
                || simple.contains("fingerprint") || idName.contains("fingerprint")
                || simple.contains("biometric") || idName.contains("biometric")
                || simple.contains("faceunlock") || idName.contains("face_unlock")) {
            return false;
        }
        boolean inAodProcess = "com.miui.aod".equals(processPkg);
        // v1.3: in SystemUI, AOD-subtree views always qualify; outside an
        // AOD subtree (the lock-screen clock) only while doze/screen-off.
        if (!inAodProcess && !aodHere && !dozeActive && !screenOff && !wakeHoldActive) return false;

        boolean classKw = simple.contains("clock") || simple.contains("aodtext")
                || simple.contains("timeview") || simple.contains("dateview")
                || simple.contains("clockview") || simple.contains("timedisplay")
                || simple.contains("datedisplay") || simple.contains("datetime")
                || simple.contains("digitaltime") || simple.contains("time_text");
        boolean idKw = idName.contains("clock") || idName.contains("aod_time")
                || idName.contains("aod_date") || idName.contains("time_text")
                || idName.contains("date_text") || idName.contains("digital_clock")
                || idName.contains("_time") || idName.contains("time_")
                || idName.contains("_date") || idName.contains("date_");
        boolean batteryKw = simple.contains("battery") || idName.contains("battery");
        boolean dozing = dozeActive || screenOff || wakeHoldActive;
        // v1.7: stock battery indicator at the top-right of the AOD
        // surface is ugly over the wallpaper; hide it during doze only
        // (lock-screen battery stays normal when awake). Icon/container
        // views qualify on the battery keyword alone while dozing, as
        // long as the subtree is small and holds nothing protected.
        if (dozing && batteryKw && !(v instanceof TextView)) {
            if (v instanceof ViewGroup) {
                int[] count = {0};
                if (hasProtectedDescendant((ViewGroup) v, count, 12)) return false;
                return count[0] <= 12;
            }
            return true;
        }

        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            CharSequence cs = tv.getText();
            String text = cs == null ? "" : cs.toString();
            float sp = textSizeSp(tv);
            if (TIME_PAT.matcher(text).matches() && (sp >= 18f || classKw || idKw)) return true;
            // Lock clocks sometimes split hour/minute into separate huge
            // digit TextViews ("03" / "39") with no colon.
            if ((dozeActive || screenOff || wakeHoldActive) && sp >= 36f
                    && text.trim().matches("\\d{1,2}")) return true;
            if (DATE_PAT.matcher(text).matches() && text.length() <= 24
                    && (sp >= 12f || classKw || idKw)) return true;
            if (batteryKw && PERCENT_PAT.matcher(text).matches()) return true;
            // Small percent text in the top-right status area while
            // dozing is the stock battery readout even without a
            // battery keyword in class/id.
            if (dozing && sp > 0f && sp <= 20f
                    && PERCENT_PAT.matcher(text).matches()
                    && isTopRight(v)) return true;
            if (classKw || idKw) return true;
            return false;
        }
        // Non-text clock containers: only strong keyword, small subtree,
        // and never if a wallpaper surface lives inside.
        if ((classKw || idKw) && v instanceof ViewGroup) {
            int[] count = {0};
            if (hasProtectedDescendant((ViewGroup) v, count, 40)) return false;
            return count[0] <= 40;
        }
        return false;
    }

    /** True if subtree is too big or contains wallpaper/notification/
     *  fingerprint views that must never be hidden with a clock container. */
    private static boolean hasProtectedDescendant(ViewGroup g, int[] count, int cap) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (++count[0] > cap) return true;
            if (c instanceof SurfaceView || c instanceof TextureView) return true;
            String cs = c.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
            String cid = idEntryName(c).toLowerCase(java.util.Locale.ROOT);
            if (cs.contains("wallpaper") || cid.contains("wallpaper")
                    || cs.contains("notification") || cid.contains("notification")
                    || cs.contains("fingerprint") || cid.contains("fingerprint")
                    || cs.contains("biometric") || cid.contains("biometric")) {
                return true;
            }
            if (c instanceof ViewGroup && hasProtectedDescendant((ViewGroup) c, count, cap)) {
                return true;
            }
        }
        return false;
    }

    private static void hideView(View v, String simple, String idName, String why) {
        synchronized (hiddenViews) {
            if (hiddenViews.containsKey(v)) {
                if (v.getAlpha() != 0f) v.setAlpha(0f);
                return;
            }
            try { v.animate().cancel(); } catch (Throwable ignored) {}
            Float fadingOrig = fadingViews.remove(v);
            hiddenViews.put(v, fadingOrig != null ? fadingOrig : v.getAlpha());
            scanHiddenNew++;
            hiddenClickable.put(v, v.isClickable());
            hiddenFocusable.put(v, v.isFocusable());
        }
        confirmedClockViews.put(v, Boolean.TRUE);
        boolean isBattery = simple.contains("battery") || idName.contains("battery")
                || (v instanceof TextView
                && PERCENT_PAT.matcher(((TextView) v).getText() == null ? ""
                        : ((TextView) v).getText().toString()).matches());
        if (isBattery) confirmedBatteryViews.put(v, Boolean.TRUE);
        v.setAlpha(0f);
        v.setClickable(false);
        v.setFocusable(false);
        String textInfo = "";
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            String text = cs == null ? "" : cs.toString();
            // Clock text is safe to log; anything else only its length.
            textInfo = TIME_PAT.matcher(text).matches()
                    ? " text=" + text.trim() : " textLen=" + text.length();
        }
        if (isBattery) {
            long sinceOff = screenOffAt > 0
                    ? SystemClock.uptimeMillis() - screenOffAt : -1;
            log("battery hidden via " + why + " sinceScreenOffMs=" + sinceOff
                    + " class=" + v.getClass().getSimpleName() + " id=" + idName);
        } else if (hideLogBudget-- > 0) {
            log("hidden view class=" + v.getClass().getName() + " id=" + idName + textInfo
                    + " via " + why);
        }
    }

    /** True when the view sits in the top-right status corner. */
    private static boolean isTopRight(View v) {
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int screenW = v.getResources().getDisplayMetrics().widthPixels;
            int screenH = v.getResources().getDisplayMetrics().heightPixels;
            if (screenW <= 0 || screenH <= 0) return false;
            return loc[0] > screenW * 0.65f && loc[1] < screenH * 0.12f;
        } catch (Throwable t) {
            return false;
        }
    }

    private static float textSizeSp(TextView tv) {
        try {
            float density = tv.getResources().getDisplayMetrics().scaledDensity;
            return density > 0 ? tv.getTextSize() / density : tv.getTextSize();
        } catch (Throwable t) {
            return 0f;
        }
    }

    private static String idEntryName(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID || id < 0) return "";
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            return "";
        }
    }


    private static java.util.List<View> collectRoots() {
        java.util.List<View> roots = new java.util.ArrayList<View>();
        synchronized (trackedRoots) { roots.addAll(trackedRoots.keySet()); }
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            java.lang.reflect.Field f = wmg.getDeclaredField("mViews");
            f.setAccessible(true);
            Object views = f.get(inst);
            if (views instanceof java.util.List) {
                for (Object v : (java.util.List<?>) views) {
                    if (v instanceof View && !roots.contains(v)) roots.add((View) v);
                }
            }
        } catch (Throwable t) {
            if (!windowScanLogged) {
                windowScanLogged = true;
                log("window enumeration unavailable, tracked roots only: " + t);
            }
        }
        return roots;
    }

    private static void dumpTree(View root) {
        try {
            StringBuilder sb = new StringBuilder();
            int[] budget = {160};
            dumpView(root, 0, sb, budget);
            log("view tree dump in " + processPkg + ":\n" + sb);
        } catch (Throwable t) {
            log("view tree dump failed: " + t);
        }
    }

    private static void dumpView(View v, int depth, StringBuilder sb, int[] budget) {
        if (v == null || budget[0]-- <= 0) return;
        for (int i = 0; i < depth && i < 12; i++) sb.append("  ");
        sb.append(v.getClass().getSimpleName());
        String id = idEntryName(v);
        if (!id.isEmpty()) sb.append(" #").append(id);
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            String text = cs == null ? "" : cs.toString();
            sb.append(TIME_PAT.matcher(text).matches()
                    ? " text=" + text.trim() : " textLen=" + text.length());
        }
        if (v instanceof ViewGroup) sb.append(" children=").append(((ViewGroup) v).getChildCount());
        sb.append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                dumpView(g.getChildAt(i), depth + 1, sb, budget);
            }
        }
    }

    private static void setBoolQuiet(Object target, String field, boolean value) {
        try { XposedHelpers.setBooleanField(target, field, value); }
        catch (Throwable ignored) {}
    }

    private void hookAll(ClassLoader loader, String className, String method, XC_MethodHook hook) {
        try {
            Class<?> clazz = XposedHelpers.findClassIfExists(className, loader);
            if (clazz == null) {
                log("skip " + className + "#" + method + " (class not found)");
                return;
            }
            java.util.Set<?> hooked = XposedBridge.hookAllMethods(clazz, method, hook);
            log("hooked " + className + "#" + method
                    + " count=" + (hooked == null ? "?" : hooked.size()));
        } catch (Throwable t) {
            log("hook failed " + className + "#" + method + ": " + t);
        }
    }

}
