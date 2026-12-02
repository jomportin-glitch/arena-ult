package io.github.p4aurecomp;

import android.app.AlertDialog;
import android.app.NativeActivity;
import android.content.DialogInterface;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * In-game host activity for Persona 4 Arena Ultimax (wraps NativeActivity / libp4au.so).
 * Provides:
 *  - Outer-left-to-right slide gesture & subtle edge grab handle to open the in-game sidebar
 *  - Live translucent Controls & Macros Editor right over the frozen gameplay frame
 *  - Physical Gamepad Hotkeys & Macros mapping dialog
 *  - Instant Replay Studio (Option C Async RAM JPEG rewind, slow-mo, A-B loop, zoom/pan/rotate, controller support)
 *  - Bug Report Debug Mode (switched seamlessly via "🐞 Bug" <-> "🎬 Replay", ROI tagging, Deep 1f capture, .zip export)
 *  - Frame Pause, Frame-by-Frame Forward (+N), Visual Frame Rewind (-N), Slow-Motion, and live settings
 */
public class GameActivity extends NativeActivity {
    private static final String TAG = "p4au-game";
    private static boolean nativeOk;

    static {
        try {
            System.loadLibrary("p4au");
            nativeOk = true;
        } catch (Throwable t) {
            Log.e(TAG, "libp4au.so load failed: " + t);
        }
    }

    private static native void nativeReloadConfig();
    private static native void nativeSetMenuPaused(boolean paused);
    private static native void nativeSetOverlaySuppressed(boolean suppressed);
    private static native void nativeSetUserFramePaused(boolean paused);
    private static native boolean nativeIsUserFramePaused();
    private static native void nativeFrameStep();
    static native void nativeFrameStepExact(int frames);
    private static native void nativeFrameRewind();
    private static native int nativeGetRewindOffset();
    private static native int nativeGetHistoryCount();
    private static native int nativeGetSpeedPct();
    private static native void nativeSetSpeedPct(int pct);
    private static native long nativeGetFrameNumber();
    private static native void nativeLeaveGame();

    // Instant Replay Studio JNI bridge (package-private for InstantReplayOverlay & BugReportOverlay).
    static native boolean nativeEnterInstantReplay(boolean fromPause);
    static native void nativeExitInstantReplay();
    static native boolean nativeIsInstantReplayActive();
    static native boolean nativeConsumeReplayExitRequest();
    static native void nativeGetReplayStatus(int[] intsOut, float[] floatsOut);
    static native void nativeReplayTogglePlay();
    static native void nativeReplaySetPlaying(boolean playing);
    static native void nativeReplayToggleReverse();
    static native void nativeReplayStep(int delta);
    static native void nativeReplayScrub(int frameIndex);
    static native void nativeReplaySetSpeed(int pct);
    static native void nativeReplayCycleSpeed(int dir);
    static native void nativeReplayToggleAbLoop();
    static native void nativeReplayClearAbLoop();
    static native void nativeReplayJumpStart();
    static native void nativeReplayToggleTrim();
    static native void nativeReplayPanBy(float dx, float dy);
    static native void nativeReplayZoomBy(float factor, float fx, float fy);
    static native void nativeReplayResetCamera();
    static native void nativeReplayCycleZoomPreset();
    static native void nativeReplayRotateCamera(int quarterTurnsCw);
    static native void nativeReplaySetCameraRot(int quarterTurnsCw);
    static native void nativeReplayToggleHud();
    static native void nativeReplaySetHoldScrub(int dir);
    static native void nativeReplayUpdatePad(long buttons, float lx, float ly, float rx, float ry, float lt, float rt);

    // Bug Report mode JNI bridge (package-private for BugReportOverlay).
    static native int nativeGetInstantReplayOffset();
    static native float[] nativeGetPresentTransform();
    static native String nativeGetReplayFrameInfo(int offset);
    static native byte[] nativeGetReplayFrameJpeg(int offset);
    static native void nativeArmDeepCapture();
    static native boolean nativeHasDeepCapture();
    static native void nativeClearDeepCapture();
    static native String nativeExportBugReport(
            String outDir, int bugOff, int beforeOff, int afterOff, boolean includeBurst,
            boolean hasRoi, float u0, float v0, float u1, float v1,
            String tags, String notes, String deviceInfo);

    private final boolean es = Locale.getDefault().getLanguage().equals("es");
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, String> config = new LinkedHashMap<>();

    private View edgePanel;
    private FrameLayout menuPanel;
    private FrameLayout editorPanel;
    private InstantReplayOverlay replayPanel;
    private FrameLayout bugReportPanel;
    private BugReportOverlay bugReportView;
    private LinearLayout pauseBarPanel;
    private TextView pauseBarLabel;
    private boolean edgeAttached;
    private boolean pauseBarAttached;
    private boolean menuOpen;
    private boolean editorOpen;
    private boolean replayOpen;
    private boolean bugReportOpen;
    private boolean replayPortrait;

    // Live UI references inside the open sidebar & pause bar.
    private TextView menuSubtitle;
    private TextView frameStatusText;
    private Button menuReplayBtn;
    private Button pauseToggleBtn;
    private Button menuRewBtn;
    private Button menuStepBtn;
    private Button pauseBarRewBtn;
    private Button pauseBarStepBtn;
    private final List<Button> speedChips = new ArrayList<>();
    private final int[] speedChipVals = {100, 75, 50, 35, 25, 10};

    private String t(String spanish, String english) { return es ? spanish : english; }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static GradientDrawable pillBg(int fillColor, int strokeColor, int strokePx, float radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0) gd.setStroke(strokePx, strokeColor);
        return gd;
    }

    private final Runnable pausePollTask = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            if (nativeOk) {
                boolean upaused = nativeIsUserFramePaused();
                if (upaused && !menuOpen && !editorOpen && !replayOpen && !bugReportOpen) {
                    ensurePauseBar();
                    refreshPauseBarText();
                } else {
                    removePauseBar();
                }
                if (menuOpen) refreshMenuPlaybackState();
            }
            ui.postDelayed(this, 180);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final View decor = getWindow().getDecorView();
        decor.post(new Runnable() {
            @Override
            public void run() {
                applyGestureExclusion(decor);
                attachEdgeHandle(decor);
            }
        });
        decor.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or_, int ob) {
                if (r - l != or_ - ol || b - t != ob - ot) applyGestureExclusion(v);
                if (!edgeAttached) attachEdgeHandle(v);
            }
        });
        ui.postDelayed(pausePollTask, 400);
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        View decor = getWindow().getDecorView();
        applyGestureExclusion(decor);
        attachEdgeHandle(decor);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            View decor = getWindow().getDecorView();
            applyGestureExclusion(decor);
            attachEdgeHandle(decor);
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(pausePollTask);
        if (nativeOk) {
            try {
                nativeExitInstantReplay();
                nativeSetOverlaySuppressed(false);
                nativeSetMenuPaused(false);
            } catch (Throwable ignored) {
            }
        }
        if (bugReportView != null) {
            bugReportView.cleanup();
            bugReportView = null;
        }
        removePanelQuiet(bugReportPanel);
        bugReportPanel = null;
        bugReportOpen = false;
        if (replayPanel != null) {
            replayPanel.cleanup();
            removePanelQuiet(replayPanel);
            replayPanel = null;
        }
        replayOpen = false;
        if (replayPortrait) {
            replayPortrait = false;
            try { setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE); } catch (Throwable ignored) {}
        }
        removePanelQuiet(editorPanel);
        editorPanel = null;
        editorOpen = false;
        removePanelQuiet(menuPanel);
        menuPanel = null;
        menuOpen = false;
        removePauseBar();
        removePanelQuiet(edgePanel);
        edgePanel = null;
        edgeAttached = false;
        super.onDestroy();
    }

    private void applyGestureExclusion(View v) {
        if (Build.VERSION.SDK_INT < 29 || v == null) return;
        int h = v.getHeight();
        if (h <= 0) return;
        int band = Math.min(h, dp(200));
        int top = Math.max(0, (h - band) / 2);
        v.setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, top, dp(42), top + band)));
    }

    private void removePanelQuiet(View v) {
        if (v == null) return;
        try {
            getWindowManager().removeViewImmediate(v);
        } catch (Throwable ignored) {
        }
    }

    /** Called from C++ (platform_android.cpp UI pipe) when a left-edge swipe is detected on the game surface. */
    public void openMenuFromNative() {
        if (isFinishing() || isDestroyed() || menuOpen || editorOpen || replayOpen || bugReportOpen) return;
        openSidebar();
    }

    /** Called from C++ when the Instant Replay hotkey or on-screen RP button is triggered. */
    public void openReplayFromNative() {
        if (isFinishing() || isDestroyed() || editorOpen || replayOpen || bugReportOpen) return;
        openInstantReplay(false);
    }

    /** Called from C++ when + (Start) is pressed during battle. */
    public void showPauseReplayPromptFromNative() {
        // Keep unobstructed during battle; open Instant Replay via sidebar, pause bar, or hotkey.
    }

    // ---- Outer-left-edge grab strip ----------------------------------------------------------------------------

    private void attachEdgeHandle(View decor) {
        if (edgeAttached || isFinishing() || isDestroyed() || decor.getWindowToken() == null) return;
        edgeAttached = true;
        try {
            FrameLayout handle = new FrameLayout(this);
            View pill = new View(this);
            pill.setBackground(pillBg(Color.argb(95, 255, 212, 48), Color.argb(135, 255, 255, 255), dp(1), dp(3)));
            FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(dp(3), dp(46), Gravity.START | Gravity.CENTER_VERTICAL);
            plp.leftMargin = dp(1);
            handle.addView(pill, plp);

            handle.setOnTouchListener(new View.OnTouchListener() {
                float downX, downY;
                long downTime;
                boolean edgeValid;
                boolean fired;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    if (menuOpen || editorOpen || replayOpen || bugReportOpen) return false;
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            downTime = e.getEventTime();
                            edgeValid = downX <= dp(20);
                            fired = false;
                            return edgeValid;
                        case MotionEvent.ACTION_MOVE: {
                            if (!edgeValid || fired) return edgeValid;
                            float dx = e.getRawX() - downX;
                            float dy = Math.abs(e.getRawY() - downY);
                            if (dy > dp(42) || dx < -dp(8)) {
                                edgeValid = false;
                                return false;
                            }
                            if (e.getEventTime() - downTime <= 550 && dx >= dp(60) && dx > dy * 1.8f) {
                                fired = true;
                                openSidebar();
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_UP: {
                            if (edgeValid && !fired) {
                                float dx = e.getRawX() - downX;
                                float dy = Math.abs(e.getRawY() - downY);
                                if (e.getEventTime() - downTime <= 550 && dx >= dp(60) && dx > dy * 1.8f) {
                                    openSidebar();
                                }
                            }
                            edgeValid = false;
                            return true;
                        }
                        default:
                            edgeValid = false;
                            return false;
                    }
                }
            });

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(16), dp(140),
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
            lp.token = decor.getWindowToken();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            lp.setTitle("p4au-edge-handle");
            getWindowManager().addView(handle, lp);
            edgePanel = handle;
        } catch (Throwable t) {
            edgeAttached = false;
            Log.w(TAG, "Edge handle attach deferred: " + t);
        }
    }

    // ---- Floating Pause Bar (visible while user-paused outside sidebar/editor/replay) --------------------------

    private void ensurePauseBar() {
        if (pauseBarAttached || isFinishing() || isDestroyed()) return;
        View decor = getWindow().getDecorView();
        if (decor == null || decor.getWindowToken() == null) return;
        pauseBarAttached = true;
        try {
            int step = FrameStepDialog.readStep(Launcher.readConfig(configFile()));
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(dp(8), dp(4), dp(8), dp(4));
            bar.setBackground(pillBg(Color.argb(198, 12, 16, 28), Color.argb(115, 255, 206, 56), dp(1), dp(14)));

            pauseBarLabel = new TextView(this);
            pauseBarLabel.setTextColor(Color.rgb(255, 224, 120));
            pauseBarLabel.setTextSize(11);
            pauseBarLabel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-2, -2);
            llp.rightMargin = dp(8);
            bar.addView(pauseBarLabel, llp);

            pauseBarRewBtn = actionBtn("◀-" + step, Color.rgb(152, 92, 24));
            pauseBarRewBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (nativeOk) {
                        nativeFrameRewind();
                        refreshPauseBarText();
                    }
                }
            });

            Button playBtn = actionBtn("▶", Color.rgb(28, 146, 96));
            playBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (nativeOk) {
                        nativeSetUserFramePaused(false);
                        removePauseBar();
                    }
                }
            });

            pauseBarStepBtn = actionBtn("+" + step + "▶", Color.rgb(34, 118, 186));
            pauseBarStepBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (nativeOk) {
                        nativeFrameStep();
                        refreshPauseBarText();
                    }
                }
            });

            Button replayBtn = actionBtn("🎬 Replay", Color.rgb(24, 134, 196));
            replayBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) { openInstantReplay(false); }
            });

            for (Button b : new Button[] {pauseBarRewBtn, playBtn, pauseBarStepBtn, replayBtn}) {
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, dp(28));
                blp.leftMargin = dp(4);
                bar.addView(b, blp);
            }

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(10);
            lp.token = decor.getWindowToken();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            lp.setTitle("p4au-pause-bar");
            getWindowManager().addView(bar, lp);
            pauseBarPanel = bar;
            refreshPauseBarText();
        } catch (Throwable t) {
            pauseBarAttached = false;
            Log.w(TAG, "Pause bar attach failed: " + t);
        }
    }

    private void refreshPauseBarText() {
        if (!pauseBarAttached || pauseBarLabel == null || !nativeOk) return;
        int off = nativeGetRewindOffset();
        long frame = nativeGetFrameNumber();
        pauseBarLabel.setText(off > 0
                ? String.format(Locale.US, "⏸ F#%d (-%d)", frame, off)
                : String.format(Locale.US, "⏸ F#%d", frame));
    }

    private void removePauseBar() {
        if (!pauseBarAttached) return;
        pauseBarAttached = false;
        removePanelQuiet(pauseBarPanel);
        pauseBarPanel = null;
        pauseBarLabel = null;
        pauseBarRewBtn = null;
        pauseBarStepBtn = null;
    }

    // ---- In-Game Sidebar Menu ----------------------------------------------------------------------------------

    private void openSidebar() {
        if (menuOpen || editorOpen || replayOpen || bugReportOpen || isFinishing() || isDestroyed()) return;
        View decor = getWindow().getDecorView();
        if (decor == null || decor.getWindowToken() == null) return;

        menuOpen = true;
        removePauseBar();
        if (nativeOk) nativeSetMenuPaused(true);

        config.clear();
        config.putAll(Launcher.readConfig(configFile()));
        speedChips.clear();

        final FrameLayout overlay = new FrameLayout(this) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    closeSidebar();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        overlay.setBackgroundColor(Color.argb(120, 4, 8, 16));
        overlay.setFocusableInTouchMode(true);
        overlay.requestFocus();
        overlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { closeSidebar(); }
        });

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int drawerW = Math.min(dp(340), Math.max(dp(260), Math.round(screenW * 0.46f)));

        LinearLayout drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setBackgroundColor(Color.argb(242, 12, 16, 26));
        drawer.setPadding(dp(14), dp(12), dp(14), dp(12));
        drawer.setClickable(true);

        // Swipe left on drawer to dismiss.
        drawer.setOnTouchListener(new View.OnTouchListener() {
            float downX;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = e.getRawX();
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    if (downX - e.getRawX() > dp(65)) closeSidebar();
                }
                return false;
            }
        });

        // Header
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("P4AU · Menu");
        title.setTextColor(Color.rgb(255, 214, 52));
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleBox.addView(title);

        menuSubtitle = new TextView(this);
        menuSubtitle.setTextColor(Color.rgb(168, 188, 212));
        menuSubtitle.setTextSize(11);
        titleBox.addView(menuSubtitle);
        hdr.addView(titleBox, new LinearLayout.LayoutParams(0, -2, 1));

        Button resumeBtn = actionBtn(t("▶ Volver", "▶ Resume"), Color.rgb(28, 146, 96));
        resumeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { closeSidebar(); }
        });
        hdr.addView(resumeBtn, new LinearLayout.LayoutParams(-2, dp(34)));
        drawer.addView(hdr, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(6), 0, dp(10));

        // 1. Instant Replay & Bug Report Studio section
        body.addView(sectionHeader(t("Repetición Instantánea y Debug", "Instant Replay & Bug Report")));

        menuReplayBtn = actionBtn(t("🎬 Instant Replay Studio", "🎬 Instant Replay Studio"), Color.rgb(22, 134, 196));
        menuReplayBtn.setTextSize(13);
        menuReplayBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { openInstantReplay(false); }
        });
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(-1, dp(40));
        rblp.bottomMargin = dp(6);
        body.addView(menuReplayBtn, rblp);

        Button bugDirectBtn = actionBtn(t("🐞 Reportar bug visual (capturar ahora)", "🐞 Visual Bug Report (capture now)"),
                Color.rgb(196, 48, 66));
        bugDirectBtn.setTextSize(13);
        bugDirectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openInstantReplay(false);
                if (replayOpen) {
                    nativeReplaySetPlaying(false);
                    switchReplayToBugReport();
                }
            }
        });
        LinearLayout.LayoutParams bdlp = new LinearLayout.LayoutParams(-1, dp(36));
        bdlp.bottomMargin = dp(8);
        body.addView(bugDirectBtn, bdlp);

        // 2. Frame Pause / Step / Rewind & Slow-Motion controls
        body.addView(sectionHeader(t("Control de cuadros y cámara lenta", "Frame & Slow-Motion Controls")));
        frameStatusText = new TextView(this);
        frameStatusText.setTextColor(Color.rgb(176, 196, 220));
        frameStatusText.setTextSize(11);
        frameStatusText.setPadding(0, 0, 0, dp(6));
        body.addView(frameStatusText);

        final int initStep = FrameStepDialog.readStep(config);
        LinearLayout frameRow = new LinearLayout(this);
        frameRow.setOrientation(LinearLayout.HORIZONTAL);
        pauseToggleBtn = actionBtn(t("⏸ Pausar", "⏸ Pause"), Color.rgb(196, 124, 24));
        pauseToggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (nativeOk) {
                    nativeSetUserFramePaused(!nativeIsUserFramePaused());
                    refreshMenuPlaybackState();
                }
            }
        });
        menuRewBtn = actionBtn("⏮ -" + initStep, Color.rgb(152, 92, 24));
        menuRewBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (nativeOk) {
                    nativeFrameRewind();
                    refreshMenuPlaybackState();
                }
            }
        });
        menuStepBtn = actionBtn("⏭ +" + initStep, Color.rgb(34, 118, 186));
        menuStepBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (nativeOk) {
                    nativeFrameStep();
                    ui.postDelayed(new Runnable() {
                        @Override
                        public void run() { refreshMenuPlaybackState(); }
                    }, 60);
                }
            }
        });

        LinearLayout.LayoutParams flp1 = new LinearLayout.LayoutParams(0, dp(34), 1.3f);
        flp1.rightMargin = dp(4);
        frameRow.addView(pauseToggleBtn, flp1);
        LinearLayout.LayoutParams flp2 = new LinearLayout.LayoutParams(0, dp(34), 0.85f);
        flp2.rightMargin = dp(4);
        frameRow.addView(menuRewBtn, flp2);
        frameRow.addView(menuStepBtn, new LinearLayout.LayoutParams(0, dp(34), 0.85f));
        body.addView(frameRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        speedRow.setPadding(0, dp(6), 0, dp(4));
        for (int i = 0; i < speedChipVals.length; i++) {
            final int pct = speedChipVals[i];
            Button chip = actionBtn(pct + "%", Color.rgb(34, 48, 70));
            chip.setTag(pct);
            chip.setTextSize(10);
            chip.setPadding(dp(2), 0, dp(2), 0);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (nativeOk) {
                        nativeSetSpeedPct(pct);
                        refreshMenuPlaybackState();
                    }
                }
            });
            speedChips.add(chip);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(28), 1);
            if (i > 0) slp.leftMargin = dp(3);
            speedRow.addView(chip, slp);
        }
        body.addView(speedRow);

        // 3. Customizable Touchscreen Controls (Live)
        body.addView(sectionHeader(t("Controles táctiles (en vivo)", "Touchscreen Controls (Live)")));

        Button editLiveBtn = actionBtn(t("✎ Editar botones y macros en pantalla", "✎ Edit Touch Controls & Macros (Live)"),
                Color.rgb(32, 136, 230));
        editLiveBtn.setTextSize(13);
        editLiveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { openLiveControlsEditor(); }
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(-1, dp(40));
        elp.topMargin = dp(4);
        elp.bottomMargin = dp(6);
        body.addView(editLiveBtn, elp);

        Button padBindBtn = actionBtn(t("🎮 Mapear mando físico (atajos y macros)", "🎮 Map Physical Gamepad (Hotkeys & Macros)"),
                Color.rgb(86, 62, 158));
        padBindBtn.setTextSize(13);
        padBindBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GamepadBindingsDialog.show(GameActivity.this, new Runnable() {
                    @Override
                    public void run() {
                        config.clear();
                        config.putAll(Launcher.readConfig(configFile()));
                        if (nativeOk) nativeReloadConfig();
                    }
                });
            }
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, dp(38));
        glp.bottomMargin = dp(8);
        body.addView(padBindBtn, glp);

        addLiveCycleRow(body, "NX_FRAME_CTRL",
                t("Botones F- / F+ en pantalla", "On-screen Frame Buttons (F- / F+)"),
                new String[] {"0", "1"},
                new String[] {"No", "Sí"},
                new String[] {"Off", "On"}, "0", true);
        addFrameStepPickerRow(body);
        addLiveCycleRow(body, "NX_SLOWMO_MODE",
                t("Botón cámara lenta", "Slow-motion button"),
                new String[] {"0", "1", "2", "3"},
                new String[] {"No", "Alternar", "Mantener", "Ciclar"},
                new String[] {"Off", "Toggle", "Hold", "Cycle"}, "0", true);
        addLiveCycleRow(body, "NX_SLOWMO_SPEED",
                t("Velocidad cámara lenta", "Slow-motion speed"),
                new String[] {"75", "50", "35", "25", "15", "10"},
                new String[] {"75%", "50%", "35%", "25%", "15%", "10%"},
                new String[] {"75%", "50%", "35%", "25%", "15%", "10%"}, "50", true);
        addLiveCycleRow(body, "NX_TOUCH_SHOW",
                t("Controles táctiles", "On-screen controls"),
                new String[] {"1", "0"},
                new String[] {"Activados", "Desactivados"},
                new String[] {"On", "Off"}, "1", true);
        addLiveCycleRow(body, "NX_TOUCH_HIDE",
                t("Ocultar controles", "Hide controls"),
                new String[] {"0", "1"},
                new String[] {"Visibles", "Invisibles"},
                new String[] {"Visible", "Invisible"}, "0", true);
        addLiveCycleRow(body, "NX_TOUCH_LABELS",
                t("Etiquetas", "Button labels"),
                new String[] {"0", "1"},
                new String[] {"P4AU (A B C D)", "Switch"},
                new String[] {"P4AU (A B C D)", "Switch"}, "0", true);
        addLiveCycleRow(body, "NX_TOUCH_STICK_MODE",
                t("Stick táctil", "Touch stick mode"),
                new String[] {"1", "0", "2"},
                new String[] {"Flotante 8-dir", "Fijo 8-dir", "Analógico"},
                new String[] {"Floating 8-Way", "Fixed 8-Way", "Classic"}, "1", true);
        addLiveCycleRow(body, "NX_TOUCH_DIAG",
                t("Sensibilidad diagonal", "Diagonal sensitivity"),
                new String[] {"1", "0", "2"},
                new String[] {"Fácil (54°)", "Equilibrada", "Estricta"},
                new String[] {"Easy (54°)", "Balanced", "Strict"}, "1", true);
        addLiveCycleRow(body, "NX_TOUCH_SIZE",
                t("Tamaño botones", "Button size"),
                new String[] {"80", "100", "115", "130"},
                new String[] {"80%", "100%", "115%", "130%"},
                new String[] {"80%", "100%", "115%", "130%"}, "100", true);
        addLiveCycleRow(body, "NX_TOUCH_OPACITY",
                t("Opacidad", "Button opacity"),
                new String[] {"30", "50", "75", "85", "100"},
                new String[] {"30%", "50%", "75%", "85%", "100%"},
                new String[] {"30%", "50%", "75%", "85%", "100%"}, "85", true);

        // 4. Live Replay & Display Settings
        body.addView(sectionHeader(t("Repetición y Video", "Replay & Display Settings")));
        if ("1".equals(config.get("NX_REWIND_BUFFER"))) config.put("NX_REWIND_BUFFER", "300");
        addLiveCycleRow(body, "NX_REWIND_BUFFER",
                t("Búfer de rebobinado visual", "Visual rewind buffer"),
                new String[] {"0", "90", "180", "300", "600"},
                new String[] {"Desactivado", "90 cuadros", "180 cuadros", "300 cuadros", "600 cuadros"},
                new String[] {"Off", "90 frames", "180 frames", "300 frames", "600 frames"}, "300", true);
        addLiveCycleRow(body, "NX_REWIND_QUALITY",
                t("Calidad de repetición", "Instant Replay quality"),
                new String[] {"0", "1", "2", "3"},
                new String[] {"360p (Mín RAM)", "540p (Rápido)", "720p (HD)", "Full HD (Q93)"},
                new String[] {"360p (Low RAM)", "540p (Fast)", "720p (HD)", "Full HD (Q93)"}, "1", true);
        addLiveCycleRow(body, "NX_REPLAY_RATE",
                t("Frecuencia de repetición", "Replay capture rate"),
                new String[] {"30", "60"},
                new String[] {"Smart 30fps", "60fps (Todos)"},
                new String[] {"Smart 30fps", "60fps (All)"}, "30", true);
        addLiveCycleRow(body, "NX_REPLAY_TELEMETRY",
                t("Telemetría de bugs (NVN)", "Bug report telemetry"),
                new String[] {"1", "0"},
                new String[] {"Activada", "Desactivada"},
                new String[] {"On", "Off"}, "1", true);
        addLiveCycleRow(body, "NX_STRETCH",
                t("Pantalla completa", "Fullscreen"),
                new String[] {"0", "1", "2"},
                new String[] {"Bordes negros", "Estirar", "Recortar"},
                new String[] {"Black bars", "Stretch", "Fill crop"}, "0", true);
        addLiveCycleRow(body, "NX_SHOW_FPS",
                t("Contador FPS", "FPS counter"),
                new String[] {"0", "1"},
                new String[] {"No", "Sí"},
                new String[] {"Off", "On"}, "0", true);
        addLiveCycleRow(body, "NX_FRAMESKIP",
                t("Saltar cuadros", "Skip frames"),
                new String[] {"1", "0"},
                new String[] {"Automático", "Nunca"},
                new String[] {"Auto", "Never"}, "1", true);
        addLiveCycleRow(body, "NX_GAMEPAD_LAYOUT",
                t("Mando físico", "Physical gamepad"),
                new String[] {"0", "1"},
                new String[] {"Nintendo", "Xbox / PC"},
                new String[] {"Nintendo", "Xbox / PC"}, "0", true);

        // 5. Exit to Launcher
        Button exitBtn = actionBtn(t("Salir al lanzador", "Exit to Launcher"), Color.rgb(148, 46, 56));
        exitBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(GameActivity.this)
                        .setTitle(t("Salir del juego", "Exit Game"))
                        .setMessage(t("¿Volver al lanzador? El progreso sin guardar se perderá.",
                                "Return to the launcher? Unsaved progress will be lost."))
                        .setPositiveButton(t("Salir", "Exit"), new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                if (nativeOk) nativeLeaveGame();
                                else finish();
                            }
                        })
                        .setNegativeButton(t("Cancelar", "Cancel"), null)
                        .show();
            }
        });
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(-1, dp(38));
        xlp.topMargin = dp(12);
        body.addView(exitBtn, xlp);

        scroll.addView(body);
        drawer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        overlay.addView(drawer, new FrameLayout.LayoutParams(drawerW, -1, Gravity.START));
        drawer.setTranslationX(-drawerW);
        drawer.animate().translationX(0).setDuration(170).start();

        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.token = decor.getWindowToken();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            lp.setTitle("p4au-ingame-menu");
            getWindowManager().addView(overlay, lp);
            menuPanel = overlay;
            refreshMenuPlaybackState();
        } catch (Throwable t) {
            menuOpen = false;
            if (nativeOk) nativeSetMenuPaused(false);
            Log.e(TAG, "In-game sidebar failed: " + t);
        }
    }

    private void closeSidebar() {
        if (!menuOpen) return;
        menuOpen = false;
        removePanelQuiet(menuPanel);
        menuPanel = null;
        menuSubtitle = null;
        frameStatusText = null;
        menuReplayBtn = null;
        pauseToggleBtn = null;
        menuRewBtn = null;
        menuStepBtn = null;
        speedChips.clear();
        if (nativeOk) {
            nativeSetMenuPaused(false);
            if (nativeIsUserFramePaused()) ensurePauseBar();
        }
    }

    private void refreshMenuPlaybackState() {
        if (!menuOpen || !nativeOk) return;
        long frame = nativeGetFrameNumber();
        int spd = nativeGetSpeedPct();
        boolean upaused = nativeIsUserFramePaused();
        int off = nativeGetRewindOffset();
        int hist = Math.max(0, nativeGetHistoryCount() - 1);

        if (menuSubtitle != null) {
            menuSubtitle.setText(String.format(Locale.US, "Frame #%d · %d%%", frame, spd));
        }
        if (menuReplayBtn != null) {
            int rate = "60".equals(config.get("NX_REPLAY_RATE")) ? 60 : 30;
            float sec = hist / (float) rate;
            menuReplayBtn.setText(hist > 0
                    ? String.format(Locale.US, t("🎬 Instant Replay (%.1fs listos)", "🎬 Instant Replay (%.1fs ready)"), sec)
                    : t("🎬 Instant Replay (sin búfer)", "🎬 Instant Replay (no buffer)"));
        }
        if (pauseToggleBtn != null) {
            pauseToggleBtn.setText(upaused ? t("▶ Quitar pausa", "▶ Unpause") : t("⏸ Pausar", "⏸ Pause"));
            pauseToggleBtn.setBackground(pillBg(upaused ? Color.rgb(28, 146, 96) : Color.rgb(196, 124, 24),
                    Color.argb(60, 255, 255, 255), dp(1), dp(6)));
        }
        if (frameStatusText != null) {
            if (off > 0) {
                frameStatusText.setText(String.format(Locale.US,
                        t("Rebobinado visual: -%d / %d cuadros", "Visual rewind: -%d / %d frames"),
                        off, hist));
            } else if (upaused) {
                frameStatusText.setText(String.format(Locale.US,
                        t("Pausado en cuadro #%d · Historial: %d cuadros", "Paused at frame #%d · History: %d frames"),
                        frame, hist));
            } else {
                frameStatusText.setText(String.format(Locale.US,
                        t("En vivo · Búfer disponible: %d cuadros", "Live · Visual buffer ready: %d frames"),
                        hist));
            }
        }
        for (Button chip : speedChips) {
            int val = (Integer) chip.getTag();
            boolean active = (val == spd);
            chip.setBackground(pillBg(active ? Color.rgb(22, 152, 114) : Color.rgb(34, 48, 70),
                    active ? Color.WHITE : Color.argb(50, 255, 255, 255), dp(1), dp(6)));
        }
    }

    // ---- Instant Replay Studio Overlay & Bug Report Mode Switcher ---------------------------------------------

    private void openInstantReplay(boolean fromPausePrompt) {
        if (replayOpen || bugReportOpen || editorOpen || isFinishing() || isDestroyed() || !nativeOk) return;
        View decor = getWindow().getDecorView();
        if (decor == null || decor.getWindowToken() == null) return;

        removePauseBar();
        if (menuOpen) {
            menuOpen = false;
            removePanelQuiet(menuPanel);
            menuPanel = null;
            menuSubtitle = null;
            frameStatusText = null;
            menuReplayBtn = null;
            pauseToggleBtn = null;
            menuRewBtn = null;
            menuStepBtn = null;
            speedChips.clear();
            nativeSetMenuPaused(false);
        }

        if (!nativeEnterInstantReplay(fromPausePrompt)) {
            Toast.makeText(this,
                    t("Sin cuadros grabados para Instant Replay (activa el búfer en Ajustes)",
                            "No recorded frames for Instant Replay (enable buffer in Settings)"),
                    Toast.LENGTH_SHORT).show();
            return;
        }

        replayOpen = true;
        Map<String, String> cfg = Launcher.readConfig(configFile());
        boolean swapAbxy = "1".equals(cfg.get("NX_GAMEPAD_LAYOUT"));

        InstantReplayOverlay overlay = new InstantReplayOverlay(this, swapAbxy, new Runnable() {
            @Override
            public void run() { closeInstantReplay(); }
        });

        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.token = decor.getWindowToken();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            lp.setTitle("p4au-instant-replay");
            getWindowManager().addView(overlay, lp);
            replayPanel = overlay;
            overlay.requestFocus();
        } catch (Throwable t) {
            replayOpen = false;
            nativeExitInstantReplay();
            Log.e(TAG, "Instant Replay overlay failed: " + t);
        }
    }

    void setReplayPortrait(boolean portrait) {
        if (!replayOpen) return;
        replayPortrait = portrait;
        try {
            setRequestedOrientation(portrait
                    ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } catch (Throwable t) {
            Log.e(TAG, "setReplayPortrait failed: " + t);
        }
    }

    boolean isReplayPortrait() { return replayPortrait; }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (replayOpen && replayPanel != null) {
            replayPanel.onOrientationChanged(newConfig.orientation == Configuration.ORIENTATION_PORTRAIT);
        }
    }

    /** Switch smoothly from Instant Replay Studio into Bug Report mode without losing frame/camera/A-B state. */
    void switchReplayToBugReport() {
        if (!replayOpen || bugReportOpen || isFinishing() || isDestroyed()) return;
        View decor = getWindow().getDecorView();
        if (decor == null || decor.getWindowToken() == null) return;

        bugReportOpen = true;
        if (replayPanel != null) replayPanel.setVisibility(View.GONE);

        final FrameLayout wrap = new FrameLayout(this) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    switchBugReportToReplay();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        wrap.setFocusableInTouchMode(true);
        wrap.requestFocus();

        BugReportOverlay panel = new BugReportOverlay(
                this,
                new Runnable() {
                    @Override
                    public void run() { switchBugReportToReplay(); }
                },
                new Runnable() {
                    @Override
                    public void run() { closeInstantReplay(); }
                });
        wrap.addView(panel, new FrameLayout.LayoutParams(-1, -1));

        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.token = decor.getWindowToken();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            lp.setTitle("p4au-bug-report");
            getWindowManager().addView(wrap, lp);
            bugReportPanel = wrap;
            bugReportView = panel;
        } catch (Throwable t) {
            bugReportOpen = false;
            panel.cleanup();
            if (replayPanel != null) replayPanel.setVisibility(View.VISIBLE);
            Log.e(TAG, "Bug Report overlay failed: " + t);
        }
    }

    /** Switch cleanly back from Bug Report mode to Instant Replay Studio. */
    void switchBugReportToReplay() {
        if (!bugReportOpen) return;
        bugReportOpen = false;
        if (bugReportView != null) {
            bugReportView.cleanup();
            bugReportView = null;
        }
        removePanelQuiet(bugReportPanel);
        bugReportPanel = null;
        if (replayPanel != null) {
            replayPanel.setVisibility(View.VISIBLE);
            replayPanel.requestFocus();
        }
    }

    private void closeInstantReplay() {
        if (bugReportOpen) {
            bugReportOpen = false;
            if (bugReportView != null) {
                bugReportView.cleanup();
                bugReportView = null;
            }
            removePanelQuiet(bugReportPanel);
            bugReportPanel = null;
        }
        if (!replayOpen) return;
        replayOpen = false;
        if (replayPanel != null) {
            replayPanel.cleanup();
            removePanelQuiet(replayPanel);
            replayPanel = null;
        }
        if (replayPortrait) {
            replayPortrait = false;
            try {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } catch (Throwable ignored) {
            }
        }
        if (nativeOk) nativeExitInstantReplay();
        removePauseBar();
    }

    // ---- Live Translucent Controls Editor Overlay --------------------------------------------------------------

    private void openLiveControlsEditor() {
        if (editorOpen || replayOpen || bugReportOpen || isFinishing() || isDestroyed()) return;
        View decor = getWindow().getDecorView();
        if (decor == null || decor.getWindowToken() == null) return;

        // Close sidebar panel without unpausing the game.
        if (menuOpen) {
            menuOpen = false;
            removePanelQuiet(menuPanel);
            menuPanel = null;
            menuSubtitle = null;
            frameStatusText = null;
            menuReplayBtn = null;
            pauseToggleBtn = null;
            menuRewBtn = null;
            menuStepBtn = null;
            speedChips.clear();
        }

        editorOpen = true;
        if (nativeOk) {
            nativeSetMenuPaused(true);
            nativeSetOverlaySuppressed(true);
        }

        final FrameLayout wrap = new FrameLayout(this) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    closeLiveControlsEditor(false);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        wrap.setFocusableInTouchMode(true);
        wrap.requestFocus();

        ControlsEditorPanel panel = new ControlsEditorPanel(
                this,
                true,
                new Runnable() {
                    @Override
                    public void run() { closeLiveControlsEditor(true); }
                },
                new Runnable() {
                    @Override
                    public void run() { closeLiveControlsEditor(false); }
                });
        wrap.addView(panel, new FrameLayout.LayoutParams(-1, -1));

        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.token = decor.getWindowToken();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            lp.setTitle("p4au-live-controls-editor");
            getWindowManager().addView(wrap, lp);
            editorPanel = wrap;
        } catch (Throwable t) {
            editorOpen = false;
            if (nativeOk) {
                nativeSetOverlaySuppressed(false);
                nativeSetMenuPaused(false);
            }
            Log.e(TAG, "Live controls editor failed: " + t);
        }
    }

    private void closeLiveControlsEditor(boolean saved) {
        if (!editorOpen) return;
        editorOpen = false;
        removePanelQuiet(editorPanel);
        editorPanel = null;
        if (nativeOk) {
            if (saved) nativeReloadConfig();
            nativeSetOverlaySuppressed(false);
            nativeSetMenuPaused(false);
            if (nativeIsUserFramePaused()) ensurePauseBar();
        }
    }

    // ---- Config & UI helpers -----------------------------------------------------------------------------------

    private File configFile() { return new File(Launcher.dataDir(), "config.txt"); }

    private void persistAndApplyConfig(boolean live) {
        if (!Launcher.dataDir().exists()) Launcher.dataDir().mkdirs();
        Launcher.writeConfig(configFile(), config);
        if (live && nativeOk) {
            nativeReloadConfig();
            refreshMenuPlaybackState();
        }
    }

    private TextView sectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.rgb(255, 214, 52));
        tv.setTextSize(13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    private Button actionBtn(String text, int bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pillBg(bg, Color.argb(60, 255, 255, 255), dp(1), dp(6)));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        return b;
    }

    private void addFrameStepPickerRow(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(3), 0, dp(3));

        TextView tv = new TextView(this);
        tv.setText(t("Cuadros por toque (F− / F+)", "Frames per press (F− / F+)"));
        tv.setTextColor(Color.rgb(232, 240, 250));
        tv.setTextSize(13);
        row.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));

        int cur = FrameStepDialog.readStep(config);
        final Button btn = actionBtn(cur + (cur == 1 ? t(" cuadro", " frame") : t(" cuadros", " frames")),
                Color.rgb(34, 52, 78));
        btn.setMinWidth(dp(106));
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int now = FrameStepDialog.readStep(config);
                FrameStepDialog.show(GameActivity.this, now, new FrameStepDialog.Listener() {
                    @Override
                    public void onStepSelected(int frames) {
                        config.put("NX_FRAME_STEP", String.valueOf(frames));
                        persistAndApplyConfig(true);
                        btn.setText(frames + (frames == 1 ? t(" cuadro", " frame") : t(" cuadros", " frames")));
                        if (menuRewBtn != null) menuRewBtn.setText("⏮ -" + frames);
                        if (menuStepBtn != null) menuStepBtn.setText("⏭ +" + frames);
                        if (pauseBarRewBtn != null) pauseBarRewBtn.setText("◀-" + frames);
                        if (pauseBarStepBtn != null) pauseBarStepBtn.setText("+" + frames + "▶");
                    }
                });
            }
        });
        row.addView(btn, new LinearLayout.LayoutParams(-2, dp(32)));
        parent.addView(row);
    }

    private void addLiveCycleRow(LinearLayout parent, final String key, String label,
                                 final String[] values, final String[] labelsEs, final String[] labelsEn,
                                 String defVal, final boolean live) {
        String cur = config.get(key);
        if (cur == null) cur = defVal;
        int initIdx = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(cur)) {
                initIdx = i;
                break;
            }
        }
        final int[] pick = {initIdx};

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(3), 0, dp(3));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.rgb(232, 240, 250));
        tv.setTextSize(13);
        row.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));

        final Button btn = actionBtn((es ? labelsEs : labelsEn)[pick[0]], Color.rgb(34, 52, 78));
        btn.setMinWidth(dp(106));
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pick[0] = (pick[0] + 1) % values.length;
                btn.setText((es ? labelsEs : labelsEn)[pick[0]]);
                config.put(key, values[pick[0]]);
                persistAndApplyConfig(live);
            }
        });
        row.addView(btn, new LinearLayout.LayoutParams(-2, dp(32)));
        parent.addView(row);
    }
}
