package org.triaevum.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONObject;
import org.triaevum.android.controls.WindroidVirtualControllerView;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Pure Android Activity hosting TriAevum.
 * Replaces SDLActivity completely, managing lifecycle, native Vulkan surface,
 * virtual overlay controls, and native game thread directly.
 */
public final class TriAevumActivity extends Activity {
    private static final String TAG = "TriAevum";

    static {
        System.loadLibrary("triaevum_title_bootstrap");
        System.loadLibrary("TriAevum");
    }

    // JNI Native bindings
    public static native void nativeSetStoragePath(String path);
    public static native void nativeSurfaceCreated(Surface surface);
    public static native void nativeSurfaceChanged(Surface surface, int width, int height);
    public static native void nativeSurfaceDestroyed();
    public static native void nativeOnPause();
    public static native void nativeOnResume();
    public static native void nativeMain(String[] args);
    public static native boolean nativeInitCustomDriver(String hookDir, String customDriverDir, String customDriverName, String tmpDir);

    public interface PreloadProgressCallback {
        void onProgress(int loaded, int total);
    }
    public static native int nativePreloadCustomTextures(String loadDirectory, PreloadProgressCallback callback);
    public static native float nativeGetGameFps();

    private FrameLayout mLayout;
    private TriAevumSurface mSurface;
    private WindroidVirtualControllerView mWindroidOverlay;
    private AndroidNativeInputTarget mInputTarget;
    // Último estado do hat (D-pad analógico) e dos gatilhos analógicos, para só enviar transições
    // e não sobrescrever botões que o mesmo controle também envia como KeyEvent.
    private int mHatX = 0;
    private int mHatY = 0;
    private boolean mAxisL2Down = false;
    private boolean mAxisR2Down = false;
    private Thread mGameThread;
    private boolean mGameStarted = false;

    private InputManager mInputManager;
    private InputManager.InputDeviceListener mInputDeviceListener;

    private TextView mTvFpsCounter;
    private final Handler mFpsHandler = new Handler(Looper.getMainLooper());
    private boolean mShowGameFps = false;
    private SharedPreferences.OnSharedPreferenceChangeListener mPrefsListener;
    private final Runnable mFpsUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            if (mShowGameFps && mTvFpsCounter != null) {
                float fps = nativeGetGameFps();
                mTvFpsCounter.setText(String.format(Locale.US, "🎮 %.1f FPS", fps));
                mTvFpsCounter.bringToFront();
                mFpsHandler.postDelayed(this, 500);
            }
        }
    };

    public void updateFpsCounterVisibility() {
        runOnUiThread(() -> {
            android.content.SharedPreferences prefs = getApplicationContext()
                .getSharedPreferences("org.triaevum.android_preferences", Context.MODE_PRIVATE);
            mShowGameFps = prefs.getBoolean("show_game_fps_counter", false);
            Log.i(TAG, "updateFpsCounterVisibility: show=" + mShowGameFps);
            mFpsHandler.removeCallbacks(mFpsUpdateRunnable);
            if (mTvFpsCounter != null) {
                if (mShowGameFps) {
                    mTvFpsCounter.bringToFront();
                    mTvFpsCounter.setVisibility(View.VISIBLE);
                    mFpsHandler.post(mFpsUpdateRunnable);
                } else {
                    mTvFpsCounter.setVisibility(View.GONE);
                }
            }
        });
    }

    public void syncDisplayRefreshRate() {
        try {
            TriAevumConfigManager cfg = new TriAevumConfigManager(this);
            updateDisplayRefreshRate(cfg.getFrameRateMode());
        } catch (Throwable t) {
            Log.w(TAG, "Failed to syncDisplayRefreshRate", t);
        }
    }

    public void updateDisplayRefreshRate(String frameRateMode) {
        runOnUiThread(() -> {
            try {
                Window window = getWindow();
                if (window == null) return;
                WindowManager.LayoutParams params = window.getAttributes();
                float targetRate = 0.0f;
                if ("Interpolated4x".equals(frameRateMode) || "Uncapped".equals(frameRateMode)) {
                    targetRate = 120.0f;
                } else if ("Interpolated3x".equals(frameRateMode)) {
                    targetRate = 90.0f;
                } else if ("Interpolated2x".equals(frameRateMode)) {
                    targetRate = 60.0f;
                } else if ("Original30".equals(frameRateMode)) {
                    targetRate = 60.0f;
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    params.preferredRefreshRate = targetRate;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mSurface != null) {
                    try {
                        Surface s = mSurface.getHolder().getSurface();
                        if (s != null && s.isValid()) {
                            s.setFrameRate(targetRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                        }
                    } catch (Throwable ignored) {}
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && targetRate > 0) {
                    Display display = null;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        display = getDisplay();
                    } else {
                        display = getWindowManager().getDefaultDisplay();
                    }
                    if (display != null) {
                        Display.Mode[] modes = display.getSupportedModes();
                        int bestModeId = 0;
                        for (Display.Mode mode : modes) {
                            if (Math.abs(mode.getRefreshRate() - targetRate) < 1.0f) {
                                bestModeId = mode.getModeId();
                                break;
                            }
                        }
                        if (bestModeId != 0) {
                            params.preferredDisplayModeId = bestModeId;
                        }
                    }
                }

                window.setAttributes(params);
                Log.i(TAG, "updateDisplayRefreshRate: requested targetRate=" + targetRate + " for mode=" + frameRateMode);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to updateDisplayRefreshRate", t);
            }
        });
    }

    private void initializeGpuDriver() {
        try {
            TriAevumCustomDriverManager driverManager = new TriAevumCustomDriverManager(this);
            TriAevumCustomDriverManager.CustomDriverInfo driver = driverManager.getSelectedDriver();
            String hookDir = getApplicationInfo().nativeLibraryDir;
            File tmpDirFile = new File(getCacheDir(), "adrenotools");
            if (!tmpDirFile.exists()) {
                tmpDirFile.mkdirs();
            }
            if (driver != null && driver.isValid()) {
                Log.i(TAG, "Loading custom GPU driver: " + driver.name + " (" + driver.libraryName + ")");
                boolean ok = nativeInitCustomDriver(
                    hookDir,
                    driver.driverDir.getAbsolutePath(),
                    driver.libraryName,
                    tmpDirFile.getAbsolutePath()
                );
                Log.i(TAG, "Custom GPU driver init result: " + ok);
            } else {
                Log.i(TAG, "Using system default GPU driver");
                nativeInitCustomDriver(hookDir, "", "", tmpDirFile.getAbsolutePath());
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to initialize custom GPU driver", t);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Initialize custom GPU driver (Turnip / adrenotools) before any Vulkan calls
        initializeGpuDriver();

        SharedPreferences appPrefs = getApplicationContext()
            .getSharedPreferences("org.triaevum.android_preferences", Context.MODE_PRIVATE);
        mPrefsListener = (sp, key) -> {
            if ("show_game_fps_counter".equals(key)) {
                Log.i(TAG, "OnSharedPreferenceChanged for show_game_fps_counter");
                updateFpsCounterVisibility();
            }
        };
        appPrefs.registerOnSharedPreferenceChangeListener(mPrefsListener);

        // Suppress verbose Qualcomm Adreno / Gralloc probing errors in Logcat
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method set = sp.getMethod("set", String.class, String.class);
            set.invoke(null, "log.tag.qdgralloc", "WARN");
            set.invoke(null, "log.tag.GraphicBufferAllocator", "WARN");
            set.invoke(null, "log.tag.Gralloc4", "WARN");
            set.invoke(null, "log.tag.AHardwareBuffer", "WARN");
        } catch (Throwable ignored) {}

        // Ensure launch profile allows 60/90/120 FPS interpolation
        try {
            new TriAevumConfigManager(this).ensureLaunchProfileOptimized();
        } catch (Throwable ignored) {}

        syncDisplayRefreshRate();

        // Enable edge-to-edge layout across the entire physical display including camera cutouts
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        hideSystemBars();

        File root = getExternalFilesDir(null);
        if (root != null) {
            nativeSetStoragePath(root.getAbsolutePath());
            File customJson = new File(root, "custom_hud_layout.json");
            // O XML é sempre a fonte de verdade: regenera o JSON padrão a cada
            // inicialização, exceto quando o usuário salvou um layout customizado.
            if (!customJson.exists() || !isUserCustomizedHudLayout(customJson)) {
                exportHudLayoutFromXml(root);
            }
        }

        mLayout = new FrameLayout(this);
        mLayout.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Create native Vulkan surface view
        int maximumShortEdge = resolveMaximumShortEdge();
        mSurface = new TriAevumSurface(this, maximumShortEdge);
        mLayout.addView(mSurface, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Create and bind virtual controller overlay
        try {
            mInputTarget = new AndroidNativeInputTarget();
            mWindroidOverlay = new WindroidVirtualControllerView(this);
            mWindroidOverlay.bindInputTarget(mInputTarget);

            // Synchronize saved preferences for controls and screen swapping
            try {
                android.content.SharedPreferences prefs = getApplicationContext()
                    .getSharedPreferences("org.triaevum.android_preferences", Context.MODE_PRIVATE);
                boolean showOverlay = prefs.getBoolean("EmulationMenuSettings_ShowOverlay", true);
                boolean autoHide = prefs.getBoolean("EmulationMenuSettings_AutoHideGamepad", true);
                boolean haptic = prefs.getBoolean("EmulationMenuSettings_HapticFeedback", true);
                boolean swapScreens = prefs.getBoolean("EmulationMenuSettings_SwapScreens", false);
                boolean touchEnabled = prefs.getBoolean("EmulationMenuSettings_TouchEnabled", false);
                mWindroidOverlay.setShowControls(showOverlay);
                mWindroidOverlay.setAutoHideGamepad(autoHide);
                mWindroidOverlay.setHapticFeedbackEnabled(haptic);
                mWindroidOverlay.setTouchEnabled(touchEnabled);
                AndroidNativeInputTarget.nativeSwapScreens(swapScreens);
                AndroidNativeInputTarget.nativeSetTouchEnabled(touchEnabled);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to sync initial control settings", t);
            }

            // Open settings dialog when the gear icon is tapped
            mWindroidOverlay.setOnSettingsClickListener(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    try {
                        TriAevumConfigDialog dialog = new TriAevumConfigDialog(this, mWindroidOverlay);
                        dialog.setOnDismissListener(d -> updateFpsCounterVisibility());
                        dialog.show();
                    } catch (Exception err) {
                        Log.e(TAG, "Failed to open settings dialog", err);
                    }
                }
            });

            mLayout.addView(mWindroidOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            Log.i(TAG, "Windroid virtual controller overlay initialized successfully");

            // Monitor physical controller (Bluetooth/USB) connections to automatically hide/show virtual controls
            try {
                mInputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
                if (mInputManager != null) {
                    mInputDeviceListener = new InputManager.InputDeviceListener() {
                        @Override
                        public void onInputDeviceAdded(int deviceId) {
                            updateControllerConnectionState();
                        }

                        @Override
                        public void onInputDeviceRemoved(int deviceId) {
                            updateControllerConnectionState();
                        }

                        @Override
                        public void onInputDeviceChanged(int deviceId) {
                            updateControllerConnectionState();
                        }
                    };
                    mInputManager.registerInputDeviceListener(mInputDeviceListener, null);
                }
                updateControllerConnectionState();
            } catch (Throwable t) {
                Log.w(TAG, "Failed to register InputDeviceListener", t);
            }
        } catch (Exception error) {
            Log.e(TAG, "Failed to initialize Windroid virtual controller overlay", error);
        }

        // Create game FPS counter overlay
        mTvFpsCounter = new TextView(this);
        mTvFpsCounter.setText("0.0 FPS");
        mTvFpsCounter.setTextColor(0xFF00E676);
        mTvFpsCounter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mTvFpsCounter.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mTvFpsCounter.setShadowLayer(4.0f, 1.5f, 1.5f, 0xFF000000);
        mTvFpsCounter.setBackgroundColor(0x77000000);
        mTvFpsCounter.setPadding(20, 10, 20, 10);
        FrameLayout.LayoutParams fpsParams = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fpsParams.gravity = Gravity.TOP | Gravity.START;
        fpsParams.setMargins(260, 24, 0, 0);
        mTvFpsCounter.setLayoutParams(fpsParams);
        mTvFpsCounter.setElevation(50.0f);
        mTvFpsCounter.setVisibility(View.GONE);
        mLayout.addView(mTvFpsCounter);
        mTvFpsCounter.bringToFront();
        updateFpsCounterVisibility();

        setContentView(mLayout);
    }

    void onSurfaceReady() {
        checkPreloadAndStartGame();
    }

    private void checkPreloadAndStartGame() {
        TriAevumConfigManager config = new TriAevumConfigManager(this);
        if (!config.isCustomTexturesEnabled() || !config.isCustomTexturesPreloadEnabled()) {
            ensureGameStarted();
            return;
        }

        String customPath = config.getCustomTexturesPath();
        File texturesDir;
        if (customPath != null && !customPath.trim().isEmpty()) {
            texturesDir = new File(customPath);
        } else {
            texturesDir = TriAevumTextureManager.getDefaultTexturesDir(this);
        }

        if (!texturesDir.exists() || !texturesDir.isDirectory()) {
            ensureGameStarted();
            return;
        }

        showPreloadOverlayAndStart(texturesDir.getAbsolutePath());
    }

    private void showPreloadOverlayAndStart(String texturesDirPath) {
        FrameLayout preloadOverlay = new FrameLayout(this);
        preloadOverlay.setBackgroundColor(0xF20B0E14);
        preloadOverlay.setClickable(true);
        preloadOverlay.setFocusable(true);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        content.setPadding(48, 32, 48, 32);

        FrameLayout.LayoutParams contentLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        contentLp.leftMargin = 80;
        contentLp.rightMargin = 80;

        TextView title = new TextView(this);
        title.setText("TRIAEVUM 3D");
        title.setTextColor(0xFFFFD700);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);

        TextView subtitle = new TextView(this);
        subtitle.setText("⚡ Pré-carregando texturas personalizadas...");
        subtitle.setTextColor(0xFFECEFF4);
        subtitle.setTextSize(14);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 12, 0, 18);

        ProgressBar progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setIndeterminate(false);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 24);
        progressBar.setLayoutParams(pbLp);

        TextView tvDetails = new TextView(this);
        tvDetails.setText("Indexando texturas...");
        tvDetails.setTextColor(0xFF90A4AE);
        tvDetails.setTextSize(12);
        tvDetails.setGravity(Gravity.CENTER);
        tvDetails.setPadding(0, 10, 0, 16);

        Button btnSkip = new Button(this);
        btnSkip.setText("Pular e Iniciar");
        btnSkip.setTextColor(0xFFCFD8DC);
        btnSkip.setTextSize(12);
        btnSkip.setBackgroundColor(0x33FFFFFF);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.gravity = Gravity.CENTER;
        btnSkip.setLayoutParams(btnLp);

        content.addView(title);
        content.addView(subtitle);
        content.addView(progressBar);
        content.addView(tvDetails);
        content.addView(btnSkip);
        preloadOverlay.addView(content, contentLp);

        mLayout.addView(preloadOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        java.util.concurrent.atomic.AtomicBoolean finishedOrSkipped = new java.util.concurrent.atomic.AtomicBoolean(false);

        Runnable finishLoading = () -> {
            if (finishedOrSkipped.compareAndSet(false, true)) {
                preloadOverlay.animate()
                    .alpha(0.0f)
                    .setDuration(300)
                    .withEndAction(() -> {
                        mLayout.removeView(preloadOverlay);
                        ensureGameStarted();
                    })
                    .start();
            }
        };

        btnSkip.setOnClickListener(v -> finishLoading.run());

        new Thread(() -> {
            try {
                int count = nativePreloadCustomTextures(texturesDirPath, (loaded, total) -> {
                    if (finishedOrSkipped.get()) return;
                    runOnUiThread(() -> {
                        if (total > 0) {
                            int pct = (int)((loaded * 100L) / total);
                            progressBar.setProgress(pct);
                            tvDetails.setText(String.format(Locale.getDefault(), "%d / %d texturas (%d%%)", loaded, total, pct));
                        }
                    });
                });
                Log.i(TAG, "Texture preloading completed: " + count + " textures loaded");
            } catch (Throwable t) {
                Log.w(TAG, "Texture preloading encountered issue: " + t.getMessage());
            }

            runOnUiThread(finishLoading);
        }, "TriAevumTexturePreloader").start();
    }

    private synchronized void ensureGameStarted() {
        if (mGameStarted) return;
        mGameStarted = true;

        TriAevumConfigManager cfg = new TriAevumConfigManager(this);
        cfg.applyLanguageAssets(cfg.getLanguageCode());

        File root = getExternalFilesDir(null);
        final String[] args = new String[] {
            "TriAevum",
            "--launch-profile", new File(root, "TriAevum.android.launch.json").getAbsolutePath(),
            "--title-plugin", new File(getApplicationInfo().nativeLibraryDir,
                "libtriaevum_title_aot.so").getAbsolutePath()
        };

        mGameThread = new Thread(() -> {
            Log.i(TAG, "Launching native game loop...");
            try {
                nativeMain(args);
            } catch (Throwable t) {
                Log.e(TAG, "Native game loop terminated with exception", t);
            }
            Log.i(TAG, "Native game loop exited");
        }, "TriAevumGameThread");
        mGameThread.start();
    }

    private int resolveMaximumShortEdge() {
        int maximumShortEdge = 720;
        File config = new File(getExternalFilesDir(null), "TriAevum.android.host.json");
        if (config.isFile()) {
            try {
                maximumShortEdge = new JSONObject(new String(Files.readAllBytes(config.toPath()), StandardCharsets.UTF_8))
                    .getInt("maximum_surface_short_edge");
                if (maximumShortEdge < 0) throw new IllegalArgumentException("Negative surface limit");
            } catch (Exception error) {
                Log.w(TAG, "Invalid Android host config; using 720p surface limit", error);
                maximumShortEdge = 720;
            }
        }
        return maximumShortEdge;
    }

    public void updateSurfaceResolution(int maximumShortEdge) {
        runOnUiThread(() -> {
            if (mSurface != null) {
                mSurface.updateSurfaceResolution(maximumShortEdge);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        nativeOnResume();
        updateFpsCounterVisibility();
        syncDisplayRefreshRate();
        updateControllerConnectionState();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
        }
    }

    private void hideSystemBars() {
        try {
            WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
            if (controller != null) {
                controller.hide(WindowInsetsCompat.Type.systemBars());
                controller.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Exception error) {
            Log.w(TAG, "Failed to set immersive sticky fullscreen", error);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        mFpsHandler.removeCallbacks(mFpsUpdateRunnable);
        nativeOnPause();
        if (mWindroidOverlay != null) {
            mWindroidOverlay.releaseAll();
        } else if (mInputTarget != null) {
            mInputTarget.releaseAll();
        }
    }

    private boolean isPhysicalGamepadConnected() {
        return GameControllerDetector.hasPhysicalGamepadConnected();
    }

    private void updateControllerConnectionState() {
        final boolean connected = isPhysicalGamepadConnected();
        runOnUiThread(() -> {
            if (mWindroidOverlay != null) {
                boolean wasConnected = mWindroidOverlay.isGamepadConnected();
                if (wasConnected != connected) {
                    mWindroidOverlay.setGamepadConnected(connected);
                    boolean autoHide = mWindroidOverlay.isAutoHideGamepad();
                    if (connected) {
                        if (autoHide) {
                            Toast.makeText(this, "Controle conectado: controles na tela ocultados", Toast.LENGTH_SHORT).show();
                            Log.i(TAG, "Controle físico detectado - controles virtuais ocultados");
                        } else {
                            Toast.makeText(this, "Controle conectado", Toast.LENGTH_SHORT).show();
                            Log.i(TAG, "Controle físico detectado - controles virtuais mantidos visíveis");
                        }
                    } else {
                        if (autoHide) {
                            Toast.makeText(this, "Controle desconectado: controles na tela restaurados", Toast.LENGTH_SHORT).show();
                            Log.i(TAG, "Controle físico desconectado - controles virtuais restaurados");
                        } else {
                            Toast.makeText(this, "Controle desconectado", Toast.LENGTH_SHORT).show();
                            Log.i(TAG, "Controle físico desconectado");
                        }
                    }
                }
            }
        });
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        InputDevice dev = event.getDevice();
        boolean isController = GameControllerDetector.isGameController(dev);
        if (isController && mWindroidOverlay != null && !mWindroidOverlay.isGamepadConnected()) {
            updateControllerConnectionState();
        }
        if (mInputTarget != null) {
            int keyCode = event.getKeyCode();
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                if (!isController) {
                    return super.dispatchKeyEvent(event);
                }
            }
            // O Android (ViewRootImpl.SyntheticJoystickHandler) converte o analógico/hat de um
            // joystick em KEYCODE_DPAD_* com FLAG_FALLBACK quando o MotionEvent não é consumido.
            // Isso fazia o analógico "virar" D-pad. O analógico já é tratado em
            // onGenericMotionEvent, então esses DPADs sintéticos são descartados.
            if (isDpadKeyCode(keyCode)
                    && (event.getFlags() & android.view.KeyEvent.FLAG_FALLBACK) != 0) {
                return true;
            }
            int hidMask = getHidMaskForKeyCode(keyCode);
            if (hidMask != 0) {
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    mInputTarget.button(hidMask, true);
                    return true;
                } else if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                    mInputTarget.button(hidMask, false);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(android.view.MotionEvent event) {
        InputDevice dev = event.getDevice();
        // Qualquer MotionEvent de joystick é tratado aqui (não só os que passam no filtro de nome do
        // GameControllerDetector). Se o evento sobrar sem consumir, o Android o converte em DPAD.
        final boolean isJoystickMove =
                (event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                        && event.getAction() == android.view.MotionEvent.ACTION_MOVE
                        && dev != null && !dev.isVirtual();
        if (mInputTarget != null && isJoystickMove) {
            if (mWindroidOverlay != null && !mWindroidOverlay.isGamepadConnected()
                    && GameControllerDetector.isGameController(dev)) {
                updateControllerConnectionState();
            }
            // Analógico esquerdo -> Circle Pad
            float x = event.getAxisValue(android.view.MotionEvent.AXIS_X);
            float y = event.getAxisValue(android.view.MotionEvent.AXIS_Y);
            if (Math.abs(x) < 0.15f) x = 0.0f;
            if (Math.abs(y) < 0.15f) y = 0.0f;
            mInputTarget.circlePad(Math.max(-1.0f, Math.min(1.0f, x)), Math.max(-1.0f, Math.min(1.0f, -y)));

            // Analógico direito -> C-Stick
            float rx = event.getAxisValue(android.view.MotionEvent.AXIS_Z);
            float ry = event.getAxisValue(android.view.MotionEvent.AXIS_RZ);
            if (rx == 0.0f && ry == 0.0f) {
                rx = event.getAxisValue(android.view.MotionEvent.AXIS_RX);
                ry = event.getAxisValue(android.view.MotionEvent.AXIS_RY);
            }
            if (Math.abs(rx) < 0.15f) rx = 0.0f;
            if (Math.abs(ry) < 0.15f) ry = 0.0f;
            mInputTarget.cStick(Math.max(-1.0f, Math.min(1.0f, rx)), Math.max(-1.0f, Math.min(1.0f, -ry)));

            // D-pad (hat): só o AXIS_HAT_X/Y físico, e só quando o estado muda.
            if (dev.getMotionRange(android.view.MotionEvent.AXIS_HAT_X, event.getSource()) != null) {
                float hatX = event.getAxisValue(android.view.MotionEvent.AXIS_HAT_X);
                float hatY = event.getAxisValue(android.view.MotionEvent.AXIS_HAT_Y);
                int newHatX = hatX < -0.5f ? -1 : (hatX > 0.5f ? 1 : 0);
                int newHatY = hatY < -0.5f ? -1 : (hatY > 0.5f ? 1 : 0);
                if (newHatX != mHatX) {
                    mInputTarget.button(1 << 5, newHatX < 0); // DPAD_LEFT
                    mInputTarget.button(1 << 4, newHatX > 0); // DPAD_RIGHT
                    mHatX = newHatX;
                }
                if (newHatY != mHatY) {
                    mInputTarget.button(1 << 6, newHatY < 0); // DPAD_UP
                    mInputTarget.button(1 << 7, newHatY > 0); // DPAD_DOWN
                    mHatY = newHatY;
                }
            }

            // Gatilhos analógicos -> ZL/ZR (agora também soltam; antes ficavam presos).
            if (dev.getMotionRange(android.view.MotionEvent.AXIS_LTRIGGER, event.getSource()) != null
                    || dev.getMotionRange(android.view.MotionEvent.AXIS_BRAKE, event.getSource()) != null) {
                float lTrigger = event.getAxisValue(android.view.MotionEvent.AXIS_LTRIGGER);
                if (lTrigger == 0.0f) lTrigger = event.getAxisValue(android.view.MotionEvent.AXIS_BRAKE);
                boolean l2 = lTrigger > 0.5f;
                if (l2 != mAxisL2Down) {
                    mInputTarget.button(1 << 14, l2);
                    mAxisL2Down = l2;
                }
            }
            if (dev.getMotionRange(android.view.MotionEvent.AXIS_RTRIGGER, event.getSource()) != null
                    || dev.getMotionRange(android.view.MotionEvent.AXIS_GAS, event.getSource()) != null) {
                float rTrigger = event.getAxisValue(android.view.MotionEvent.AXIS_RTRIGGER);
                if (rTrigger == 0.0f) rTrigger = event.getAxisValue(android.view.MotionEvent.AXIS_GAS);
                boolean r2 = rTrigger > 0.5f;
                if (r2 != mAxisR2Down) {
                    mInputTarget.button(1 << 15, r2);
                    mAxisR2Down = r2;
                }
            }

            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    private static boolean isDpadKeyCode(int keyCode) {
        return keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                || keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    private static int getHidMaskForKeyCode(int keyCode) {
        switch (keyCode) {
            case android.view.KeyEvent.KEYCODE_BUTTON_A:
                return 1 << 0;
            case android.view.KeyEvent.KEYCODE_BUTTON_B:
                return 1 << 1;
            case android.view.KeyEvent.KEYCODE_BUTTON_SELECT:
            case android.view.KeyEvent.KEYCODE_BACK:
                return 1 << 2;
            case android.view.KeyEvent.KEYCODE_BUTTON_START:
            case android.view.KeyEvent.KEYCODE_MENU:
                return 1 << 3;
            case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:
                return 1 << 4;
            case android.view.KeyEvent.KEYCODE_DPAD_LEFT:
                return 1 << 5;
            case android.view.KeyEvent.KEYCODE_DPAD_UP:
                return 1 << 6;
            case android.view.KeyEvent.KEYCODE_DPAD_DOWN:
                return 1 << 7;
            case android.view.KeyEvent.KEYCODE_BUTTON_R1:
                return 1 << 8;
            case android.view.KeyEvent.KEYCODE_BUTTON_L1:
                return 1 << 9;
            case android.view.KeyEvent.KEYCODE_BUTTON_X:
                return 1 << 10;
            case android.view.KeyEvent.KEYCODE_BUTTON_Y:
                return 1 << 11;
            case android.view.KeyEvent.KEYCODE_BUTTON_L2:
                return 1 << 14;
            case android.view.KeyEvent.KEYCODE_BUTTON_R2:
                return 1 << 15;
            default:
                return 0;
        }
    }

    private boolean isUserCustomizedHudLayout(File jsonFile) {
        try (java.io.FileInputStream fis = new java.io.FileInputStream(jsonFile)) {
            byte[] data = new byte[(int) jsonFile.length()];
            //noinspection ResultOfMethodCallIgnored
            fis.read(data);
            org.json.JSONObject j = new org.json.JSONObject(new String(data, java.nio.charset.StandardCharsets.UTF_8));
            // Se o arquivo não tiver version >= 2 ou canvas_width, deve ser re-exportado com as novas coordenadas widescreen
            if (j.optInt("version", 1) < 2 || !j.has("canvas_width")) {
                return false;
            }
            return j.optBoolean("user_customized", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void exportHudLayoutFromXml(File root) {
        try {
            android.view.View hudView = getLayoutInflater().inflate(R.layout.hud_gameplay_layout, null);
            if (hudView == null) return;

            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int screenWidth = Math.max(dm.widthPixels, dm.heightPixels);
            int screenHeight = Math.min(dm.widthPixels, dm.heightPixels);

            hudView.setLayoutParams(new android.widget.RelativeLayout.LayoutParams(screenWidth, screenHeight));
            hudView.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(screenWidth, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(screenHeight, android.view.View.MeasureSpec.EXACTLY)
            );
            hudView.layout(0, 0, screenWidth, screenHeight);

            // Calcula escala widescreen: altura fixa em 240, largura proporcional à proporção real da tela
            float scale = (float) screenHeight / 240.0f;
            float canvasWidth = (float) screenWidth / scale;
            float canvasHeight = 240.0f;

            JSONObject hudJson = new JSONObject();
            hudJson.put("version", 2);
            hudJson.put("screen_width", screenWidth);
            hudJson.put("screen_height", screenHeight);
            hudJson.put("canvas_width", canvasWidth);
            hudJson.put("canvas_height", canvasHeight);

            exportViewToCanvas(hudView, R.id.hud_btn_a, "btn_a", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_btn_b, "btn_b", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_btn_x, "btn_x", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_btn_y, "btn_y", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_btn_zr, "btn_zr", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_btn_zl, "btn_zl", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_diamond_cluster, "diamond_cluster", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_top_left_status, "status", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_bottom_left_collectibles, "rupees", hudJson, scale, canvasWidth, canvasHeight);
            exportViewToCanvas(hudView, R.id.hud_dpad_item_cluster, "dpad_items", hudJson, scale, canvasWidth, canvasHeight);

            File targetFile = new File(root, "custom_hud_layout.json");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(targetFile)) {
                fos.write(hudJson.toString(2).getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            Log.i(TAG, "Exported custom HUD layout from XML to " + targetFile.getAbsolutePath() + ": " + hudJson.toString());
        } catch (Throwable t) {
            Log.e(TAG, "Failed to export HUD layout from XML", t);
        }
    }

    private void exportViewToCanvas(android.view.View root, int viewId, String key, JSONObject out,
                                    float scale, float canvasWidth, float canvasHeight) {
        android.view.View target = root.findViewById(viewId);
        if (target == null) return;
        float x = target.getLeft() + target.getTranslationX();
        float y = target.getTop() + target.getTranslationY();
        android.view.View parent = (android.view.View) target.getParent();
        while (parent != null && parent != root) {
            x += parent.getLeft() + parent.getTranslationX();
            y += parent.getTop() + parent.getTranslationY();
            parent = (parent.getParent() instanceof android.view.View) ? (android.view.View) parent.getParent() : null;
        }
        float w = target.getWidth() > 0 ? target.getWidth() : target.getMeasuredWidth();
        float h = target.getHeight() > 0 ? target.getHeight() : target.getMeasuredHeight();

        float rawCanvasX = x / scale;
        float rawCanvasY = y / scale;
        float canvasW = w / scale;
        float canvasH = h / scale;

        // Permite navegação pelas bordas completas da tela widescreen
        float canvasX = Math.max(0.0f, Math.min(canvasWidth - canvasW, rawCanvasX));
        float canvasY = Math.max(0.0f, Math.min(canvasHeight - canvasH, rawCanvasY));

        try {
            JSONObject obj = new JSONObject();
            obj.put("x", canvasX);
            obj.put("y", canvasY);
            obj.put("width", canvasW);
            obj.put("height", canvasH);
            out.put(key, obj);
        } catch (Exception ignored) {}
    }

    public void openHudLayoutEditor() {
        File root = getExternalFilesDir(null);
        if (root == null) return;
        HudLayoutEditorOverlay editor = new HudLayoutEditorOverlay(this, root, new HudLayoutEditorOverlay.Callback() {
            @Override
            public void onSaved(HudLayoutEditorOverlay overlay) {
                mLayout.removeView(overlay);
            }

            @Override
            public void onCancelled(HudLayoutEditorOverlay overlay) {
                mLayout.removeView(overlay);
            }
        });
        mLayout.addView(editor, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public void restoreDefaultHudLayout() {
        File root = getExternalFilesDir(null);
        if (root != null) {
            exportHudLayoutFromXml(root);
            android.widget.Toast.makeText(this, "Layout do HUD restaurado para o padrão!", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    public void openVirtualControlsEditor() {
        if (mWindroidOverlay == null) return;
        mWindroidOverlay.startEditing();

        // Barra de ferramentas superior para o editor de controles virtuais
        final LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#EE0F141C"));
        int padH = Math.round(12f * getResources().getDisplayMetrics().density);
        int padV = Math.round(6f * getResources().getDisplayMetrics().density);
        bar.setPadding(padH, padV, padH, padV);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        bar.setLayoutParams(lp);

        // Título e subtítulo
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleBox.setLayoutParams(titleLp);

        TextView title = new TextView(this);
        title.setText("🎮 Editor de Controles Virtuais");
        title.setTextColor(Color.parseColor("#FFC107"));
        title.setTextSize(13);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        titleBox.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Toque e arraste os botões para onde quiser na tela");
        sub.setTextColor(Color.parseColor("#8B9BB4"));
        sub.setTextSize(10);
        titleBox.addView(sub);
        bar.addView(titleBox);

        int btnH = Math.round(34f * getResources().getDisplayMetrics().density);
        int marginR = Math.round(6f * getResources().getDisplayMetrics().density);

        // Botão Restaurar Padrão
        Button btnReset = new Button(this);
        btnReset.setText("↺ Padrão");
        btnReset.setTextColor(Color.WHITE);
        btnReset.setTextSize(11);
        btnReset.setBackgroundResource(R.drawable.btn_dark);
        LinearLayout.LayoutParams btnResetLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, btnH);
        btnResetLp.rightMargin = marginR;
        btnReset.setLayoutParams(btnResetLp);
        btnReset.setPadding(padH, 0, padH, 0);
        btnReset.setOnClickListener(v -> {
            mWindroidOverlay.resetControlPositions();
            android.widget.Toast.makeText(this, "Posições dos controles restauradas para o padrão!", android.widget.Toast.LENGTH_SHORT).show();
        });
        bar.addView(btnReset);

        // Botão Cancelar
        Button btnCancel = new Button(this);
        btnCancel.setText("Cancelar");
        btnCancel.setTextColor(Color.WHITE);
        btnCancel.setTextSize(11);
        btnCancel.setBackgroundResource(R.drawable.btn_dark);
        LinearLayout.LayoutParams btnCancelLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, btnH);
        btnCancelLp.rightMargin = marginR;
        btnCancel.setLayoutParams(btnCancelLp);
        btnCancel.setPadding(padH, 0, padH, 0);
        btnCancel.setOnClickListener(v -> {
            mWindroidOverlay.cancelEditing();
            mLayout.removeView(bar);
        });
        bar.addView(btnCancel);

        // Botão Salvar
        Button btnSave = new Button(this);
        btnSave.setText("💾 Salvar");
        btnSave.setTextColor(Color.parseColor("#1A1500"));
        btnSave.setTextSize(11);
        btnSave.setTypeface(null, android.graphics.Typeface.BOLD);
        btnSave.setBackgroundResource(R.drawable.btn_gold);
        LinearLayout.LayoutParams btnSaveLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, btnH);
        btnSave.setLayoutParams(btnSaveLp);
        btnSave.setPadding(Math.round(14f * getResources().getDisplayMetrics().density), 0, Math.round(14f * getResources().getDisplayMetrics().density), 0);
        btnSave.setOnClickListener(v -> {
            mWindroidOverlay.saveControlPositions();
            mLayout.removeView(bar);
            android.widget.Toast.makeText(this, "Posições dos controles salvas com sucesso!", android.widget.Toast.LENGTH_SHORT).show();
        });
        bar.addView(btnSave);

        mLayout.addView(bar);
    }

    // -------------------------------------------------------------------------
    // Save Data Export & Import (Storage Access Framework)
    // -------------------------------------------------------------------------

    public static final int REQUEST_CODE_EXPORT_SAVE = 2001;
    public static final int REQUEST_CODE_IMPORT_SAVE = 2002;
    public static final int REQUEST_CODE_SELECT_TEXTURE_DIR = 2003;
    public static final int REQUEST_CODE_INSTALL_DRIVER = 2004;
    public static final int REQUEST_CODE_STORAGE_PERMISSION = 2005;

    public interface SaveActionListener {
        void onSaveOperationCompleted();
    }

    public interface TextureDirSelectedListener {
        void onTextureDirSelected(String path);
    }

    public interface DriverInstallListener {
        void onDriverInstalled(TriAevumCustomDriverManager.CustomDriverInfo driver);
    }

    private SaveActionListener mSaveActionListener;
    private TextureDirSelectedListener mTextureDirSelectedListener;
    private DriverInstallListener mDriverInstallListener;

    public void startInstallDriverFlow(DriverInstallListener listener) {
        mDriverInstallListener = listener;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
                "*/*"
            });
            startActivityForResult(intent, REQUEST_CODE_INSTALL_DRIVER);
        } catch (Exception e) {
            Log.e(TAG, "Falha ao iniciar seletor de driver", e);
            android.widget.Toast.makeText(this, "Erro ao abrir seletor de arquivos: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    public void setSaveActionListener(SaveActionListener listener) {
        mSaveActionListener = listener;
    }

    public void setTextureDirSelectedListener(TextureDirSelectedListener listener) {
        mTextureDirSelectedListener = listener;
    }

    public void startSelectTextureDirFlow(TextureDirSelectedListener listener) {
        mTextureDirSelectedListener = listener;
        // O caminho da pasta é lido por File/JNI, então precisa de "gerenciar todos os arquivos".
        if (!TriAevumStoragePermission.hasAccess(this)) {
            android.widget.Toast.makeText(this, "Ative 'Permitir gerenciar todos os arquivos' para usar texturas customizadas.", android.widget.Toast.LENGTH_LONG).show();
            TriAevumStoragePermission.request(this, REQUEST_CODE_STORAGE_PERMISSION);
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQUEST_CODE_SELECT_TEXTURE_DIR);
        } catch (Exception e) {
            Log.e(TAG, "Falha ao iniciar seletor de diretório de texturas", e);
            android.widget.Toast.makeText(this, "Erro ao abrir seletor de pasta: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    public void startExportSaveFlow(SaveActionListener listener) {
        mSaveActionListener = listener;
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            String timestamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(new java.util.Date());
            intent.putExtra(Intent.EXTRA_TITLE, "TriAevum_Save_" + timestamp + ".zip");
            startActivityForResult(intent, REQUEST_CODE_EXPORT_SAVE);
        } catch (Exception e) {
            Log.e(TAG, "Falha ao iniciar seletor de exportação de save", e);
            android.widget.Toast.makeText(this, "Erro ao abrir seletor de arquivo: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    public void startImportSaveFlow(SaveActionListener listener) {
        mSaveActionListener = listener;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
                "*/*"
            });
            startActivityForResult(intent, REQUEST_CODE_IMPORT_SAVE);
        } catch (Exception e) {
            Log.e(TAG, "Falha ao iniciar seletor de importação de save", e);
            android.widget.Toast.makeText(this, "Erro ao abrir seletor de arquivo: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CODE_STORAGE_PERMISSION && TriAevumStoragePermission.hasAccess(this)) {
            startSelectTextureDirFlow(mTextureDirSelectedListener);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getBooleanExtra("open_config", false)) {
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    try {
                        TriAevumConfigDialog dialog = new TriAevumConfigDialog(this, mWindroidOverlay);
                        dialog.setOnDismissListener(d -> updateFpsCounterVisibility());
                        dialog.show();
                        if (intent.getBooleanExtra("scroll_to_gpu_driver", false)) {
                            dialog.scrollToGpuDriver();
                        }
                    } catch (Exception err) {
                        Log.e(TAG, "Failed to open settings dialog from intent", err);
                    }
                }
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_STORAGE_PERMISSION) {
            // A tela de configurações devolve RESULT_CANCELED mesmo quando o usuário ativou.
            if (TriAevumStoragePermission.hasAccess(this)) {
                startSelectTextureDirFlow(mTextureDirSelectedListener);
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }

        Uri uri = data.getData();
        if (requestCode == REQUEST_CODE_EXPORT_SAVE) {
            android.widget.Toast.makeText(this, "Exportando save...", android.widget.Toast.LENGTH_SHORT).show();
            TriAevumSaveManager.exportSaveToUri(this, uri, new TriAevumSaveManager.SaveCallback<String>() {
                @Override
                public void onSuccess(String result) {
                    android.widget.Toast.makeText(TriAevumActivity.this, "✅ " + result, android.widget.Toast.LENGTH_LONG).show();
                    if (mSaveActionListener != null) {
                        mSaveActionListener.onSaveOperationCompleted();
                    }
                }

                @Override
                public void onError(Exception error) {
                    android.widget.Toast.makeText(TriAevumActivity.this, "❌ Erro ao exportar save: " + error.getMessage(), android.widget.Toast.LENGTH_LONG).show();
                }
            });
        } else if (requestCode == REQUEST_CODE_IMPORT_SAVE) {
            android.widget.Toast.makeText(this, "Importando save...", android.widget.Toast.LENGTH_SHORT).show();
            TriAevumSaveManager.importSaveFromUri(this, uri, new TriAevumSaveManager.SaveCallback<Integer>() {
                @Override
                public void onSuccess(Integer count) {
                    android.widget.Toast.makeText(TriAevumActivity.this, "✅ Save importado com sucesso (" + count + " arquivos)!", android.widget.Toast.LENGTH_LONG).show();
                    if (mSaveActionListener != null) {
                        mSaveActionListener.onSaveOperationCompleted();
                    }
                }

                @Override
                public void onError(Exception error) {
                    android.widget.Toast.makeText(TriAevumActivity.this, "❌ Erro ao importar save: " + error.getMessage(), android.widget.Toast.LENGTH_LONG).show();
                }
            });
        } else if (requestCode == REQUEST_CODE_SELECT_TEXTURE_DIR) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}

            String resolvedPath = TriAevumTextureManager.resolvePathFromTreeUri(this, uri);
            if (resolvedPath != null && !resolvedPath.trim().isEmpty()) {
                TriAevumConfigManager config = new TriAevumConfigManager(this);
                config.setCustomTexturesPath(resolvedPath);
                config.setCustomTexturesEnabled(true);
                TriAevumConfigManager.nativeReloadGraphicsSettings();
                android.widget.Toast.makeText(this, "✅ Pasta de texturas selecionada:\n" + resolvedPath, android.widget.Toast.LENGTH_LONG).show();
                if (mTextureDirSelectedListener != null) {
                    mTextureDirSelectedListener.onTextureDirSelected(resolvedPath);
                }
            } else {
                android.widget.Toast.makeText(this, "⚠️ Não foi possível resolver o caminho do diretório selecionado.", android.widget.Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQUEST_CODE_INSTALL_DRIVER) {
            android.widget.Toast.makeText(this, "Instalando driver Turnip...", android.widget.Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    String fileName = "turnip_driver.zip";
                    android.database.Cursor cursor = getContentResolver().query(uri, null, null, null, null);
                    if (cursor != null) {
                        try {
                            if (cursor.moveToFirst()) {
                                int nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                                if (nameIndex >= 0) {
                                    fileName = cursor.getString(nameIndex);
                                }
                            }
                        } finally {
                            cursor.close();
                        }
                    }

                    TriAevumCustomDriverManager manager = new TriAevumCustomDriverManager(TriAevumActivity.this);
                    TriAevumCustomDriverManager.CustomDriverInfo installed = manager.installDriverFromZip(uri, fileName);

                    runOnUiThread(() -> {
                        android.widget.Toast.makeText(TriAevumActivity.this,
                                "✅ Driver instalado: " + installed.name + "\nReinicie o jogo para aplicar.",
                                android.widget.Toast.LENGTH_LONG).show();
                        if (mDriverInstallListener != null) {
                            mDriverInstallListener.onDriverInstalled(installed);
                        }
                    });
                } catch (Exception e) {
                    Log.e(TAG, "Erro ao instalar driver Turnip", e);
                    runOnUiThread(() -> {
                        android.widget.Toast.makeText(TriAevumActivity.this,
                                "❌ Erro ao instalar driver: " + e.getMessage(),
                                android.widget.Toast.LENGTH_LONG).show();
                    });
                }
            }, "DriverInstallerThread").start();
        }
    }

    @Override
    protected void onDestroy() {
        if (mInputManager != null && mInputDeviceListener != null) {
            try {
                mInputManager.unregisterInputDeviceListener(mInputDeviceListener);
            } catch (Throwable ignored) {}
        }
        if (mPrefsListener != null) {
            getApplicationContext().getSharedPreferences("org.triaevum.android_preferences", Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(mPrefsListener);
        }
        super.onDestroy();
        // Clean process termination to prevent dirty static globals from persisting
        // across consecutive app launches on Android Bionic.
        Process.killProcess(Process.myPid());
    }
}
