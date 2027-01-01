package io.github.olcayseygan.zerohourreforged;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.view.SurfaceHolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

/**
 * SDL's activity with the game's folders filled in. The root is Documents/ZhReforged once Android grants
 * all-files access ("All files access", MANAGE_EXTERNAL_STORAGE), so the player's files outlive an uninstall;
 * without it the app's external files folder (/sdcard/Android/data/<package>/files) is used, which adb and a
 * file manager can reach and no permission guards:
 *
 *   <root>/                    the install root: Zero Hour's *.big (INIZH.big among them)
 *   <root>/ZH_Generals/        the original Generals' *.big, as in GeneralsMD/Run
 *   <root>/overlay/            the fork's own data (Tools/stage-overlay.sh's folder)
 *   <root>/Command and Conquer Generals Zero Hour Data/   settings, saves, replays and the logs
 *
 * The game reads HOME and XDG_DATA_HOME as on Linux, so they are set before the native library starts.
 * LauncherActivity runs first and fills the root on the first run; adb can still start this one directly.
 */
public class ZeroHourActivity extends SDLActivity {
    private static final String TAG = "ZeroHourReforged";

    /** A game is up in this process: the launcher icon goes straight back to it. */
    static volatile boolean running;

    /** The folder under Documents the player's files live in, once all-files access is granted. */
    static final String DOCUMENTS_FOLDER = "ZhReforged";

    /** Whether Android grants this app access to shared storage ("All files access"). */
    static boolean documentsAllowed() {
        return Environment.isExternalStorageManager();
    }

    /** Documents/ZhReforged: game data, mods, settings and saves that outlive an uninstall. */
    static File documentsFolder() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), DOCUMENTS_FOLDER);
    }

    private static boolean sMoved;

    /**
     * The game's root folder.  With all-files access it is Documents/ZhReforged, and the app's old
     * Android/data folder is moved into it once.  Without the access -- or if the move fails -- the old
     * folder is used, so the game always starts.
     */
    static File dataFolder(Context context) {
        if (documentsAllowed()) {
            File target = documentsFolder();
            if (target.isDirectory() || target.mkdirs()) {
                if (!sMoved)
                    sMoved = moveInto(context.getExternalFilesDir(null), target);
                if (sMoved)
                    return target;
            }
        }
        File folder = context.getExternalFilesDir(null);
        return folder != null ? folder : context.getFilesDir();
    }

    /**
     * Moves every entry of old into target, merging, by rename alone (instant on one volume).  On a
     * failure everything moved is put back, so the old folder stays whole and the next launch retries.
     */
    private static boolean moveInto(File old, File target) {
        if (old == null || !old.isDirectory())
            return true;
        List<File[]> moved = new ArrayList<>();
        if (moveTree(old, target, moved))
            return true;
        for (int i = moved.size() - 1; i >= 0; i--) {
            File[] pair = moved.get(i);
            pair[1].renameTo(pair[0]);
        }
        return false;
    }

    private static boolean moveTree(File from, File to, List<File[]> moved) {
        String[] names = from.list();
        if (names == null)
            return true;
        for (String name : names) {
            File a = new File(from, name), b = new File(to, name);
            if (!b.exists() && a.renameTo(b)) {
                moved.add(new File[] { a, b });
            } else if (a.isDirectory()) {
                if (!b.isDirectory() && !b.mkdirs())
                    return false;
                if (!moveTree(a, b, moved))
                    return false;
                a.delete(); // only removes it when empty
            } else if (!b.exists() || a.lastModified() > b.lastModified()) {
                // the old copy is the only one, or the newer one: it wins
                if ((b.exists() && !b.delete()) || !a.renameTo(b))
                    return false;
                moved.add(new File[] { a, b });
            } else if (!a.delete()) {
                // the target already holds the newer copy
                return false;
            }
        }
        return true;
    }

    private File dataFolder() {
        return dataFolder(this);
    }

    @Override
    protected void onDestroy() {
        running = false;
        super.onDestroy();
    }

    private String shaderCacheVersion() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.getLongVersionCode() + "-" + info.lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            // A fresh namespace is safe even if package metadata cannot be read.
            return "temporary-" + System.currentTimeMillis();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        running = true;
        String data = dataFolder().getAbsolutePath();
        try {
            Os.setenv("HOME", data, true);
            Os.setenv("XDG_DATA_HOME", data, true);
            String launchArgs = getIntent() != null ? getIntent().getStringExtra("args") : null;
            boolean gpuCreationLog = launchArgs != null && launchArgs.contains("-gpucreationlog");
            if (gpuCreationLog) {
                Os.setenv("ZH_GPU_CREATION_LOG", "1", true);
            } else {
                Os.unsetenv("ZH_GPU_CREATION_LOG");
            }
            if (gpuCreationLog) getIntent().putExtra("args", launchArgs.replace("-gpucreationlog", "").trim());
            SharedPreferences prefs = getSharedPreferences("launcher", MODE_PRIVATE);
            File shaderCache = new File(getCacheDir(), "shaders-v1-" + shaderCacheVersion());
            boolean cacheReady = shaderCache.isDirectory() || shaderCache.mkdirs();
            Os.setenv("ZH_SHADER_CACHE_DIR", prefs.getBoolean(LauncherActivity.PREF_SHADER_CACHE, true) && cacheReady
                ? shaderCache.getAbsolutePath() : "", true);
            Os.setenv("ZH_ANDROID_SHADOW_MODE", String.valueOf(prefs.getInt(LauncherActivity.PREF_SHADOW_MODE, 2)), true);
            Os.setenv("ZH_ANDROID_CLOUD_SHADOWS", prefs.getBoolean(LauncherActivity.PREF_CLOUD_SHADOWS, true) ? "1" : "0", true);
            Os.setenv("ZH_ANDROID_WRECK_LIMIT", String.valueOf(prefs.getInt(LauncherActivity.PREF_WRECK_LIMIT, 150)), true);
            int renderLines = prefs.getInt(LauncherActivity.PREF_RENDER_LINES, 720);
            int preloadMode = prefs.getInt(LauncherActivity.PREF_PRELOAD_MODE, 1);
            int preloadMs = preloadMode == 0 ? 0 : preloadMode == 1 ? 6000 : preloadMode == 2 ? 12000 : 15000;
            boolean preloadOther = (preloadMode == 3);
            int particleCap = prefs.getInt(LauncherActivity.PREF_PARTICLE_CAP, 800);
            boolean gpuOcean = prefs.getBoolean(LauncherActivity.PREF_GPU_OCEAN, false);
            boolean healthBarCull = prefs.getBoolean(LauncherActivity.PREF_HEALTHBAR_CULL, true);
            boolean dynamicLod = prefs.getBoolean(LauncherActivity.PREF_DYNAMIC_LOD, true);
            String presentMode = prefs.getString(LauncherActivity.PREF_PRESENT_MODE, "auto");
            int fpsCap = prefs.getInt(LauncherActivity.PREF_FPS_CAP, 60);
            String mipBias = prefs.getString(LauncherActivity.PREF_MIP_BIAS, "0.0");
            boolean railEnabled = prefs.getBoolean(LauncherActivity.PREF_RAIL_ENABLED, true);
            String railSide = prefs.getString(LauncherActivity.PREF_RAIL_SIDE, "left");
            int railCols = prefs.getInt(LauncherActivity.PREF_RAIL_COLS, 1);
            String railScale = prefs.getString(LauncherActivity.PREF_RAIL_SCALE, "medium");
            String railAlpha = prefs.getString(LauncherActivity.PREF_RAIL_ALPHA, "medium");
            boolean railHaptics = prefs.getBoolean(LauncherActivity.PREF_RAIL_HAPTICS, true);
            boolean railFps = prefs.getBoolean(LauncherActivity.PREF_RAIL_FPS, true);
            boolean railGroups = prefs.getBoolean(LauncherActivity.PREF_RAIL_GROUPS, true);
            int railMask = prefs.getInt(LauncherActivity.PREF_RAIL_MASK, 0xFFFFF);
            boolean smokeSortQuant = prefs.getBoolean(LauncherActivity.PREF_SMOKE_SORT_QUANT, true);
            int railAlphaPct = prefs.getInt(LauncherActivity.PREF_RAIL_ALPHA_PCT, 85);
            int railScalePct = prefs.getInt(LauncherActivity.PREF_RAIL_SCALE_PCT, 100);
            int boxDelayMs = prefs.getInt(LauncherActivity.PREF_TOUCH_BOX_DELAY, 250);
            int panPct = prefs.getInt(LauncherActivity.PREF_TOUCH_PAN_PCT, 100);
            int zoomPct = prefs.getInt(LauncherActivity.PREF_TOUCH_ZOOM_PCT, 100);

            Os.setenv("ZH_ANDROID_RENDER_LINES", String.valueOf(renderLines), true);
            Os.setenv("ZH_ANDROID_PRELOAD_MS", String.valueOf(preloadMs), true);
            Os.setenv("ZH_ANDROID_PRELOAD_OTHER", preloadOther ? "1" : "0", true);
            Os.setenv("ZH_ANDROID_PARTICLE_CAP", String.valueOf(particleCap), true);
            Os.setenv("ZH_ANDROID_GPU_OCEAN", gpuOcean ? "1" : "0", true);
            Os.setenv("ZH_ANDROID_HEALTHBAR_CULL", healthBarCull ? "1" : "0", true);
            Os.setenv("ZH_ANDROID_DYNAMIC_LOD", dynamicLod ? "1" : "0", true);
            Os.setenv("ZH_ANDROID_PRESENT_MODE", presentMode != null ? presentMode : "auto", true);
            Os.setenv("ZH_ANDROID_FPS_CAP", String.valueOf(fpsCap), true);
            Os.setenv("ZH_ANDROID_MIP_BIAS", mipBias != null ? mipBias : "0.0", true);
            Os.setenv("ZH_ANDROID_SMOKE_SORT_QUANT", smokeSortQuant ? "24" : "0", true);
            Os.setenv("ZH_RAIL_ENABLED", railEnabled ? "1" : "0", true);
            Os.setenv("ZH_RAIL_SIDE", railSide != null ? railSide : "left", true);
            Os.setenv("ZH_RAIL_COLS", String.valueOf(railCols), true);
            Os.setenv("ZH_RAIL_SCALE", railScale != null ? railScale : "medium", true);
            Os.setenv("ZH_RAIL_SCALE_PCT", String.valueOf(railScalePct), true);
            Os.setenv("ZH_RAIL_ALPHA", railAlpha != null ? railAlpha : "medium", true);
            Os.setenv("ZH_RAIL_ALPHA_PCT", String.valueOf(railAlphaPct), true);
            Os.setenv("ZH_RAIL_HAPTICS", railHaptics ? "1" : "0", true);
            Os.setenv("ZH_RAIL_FPS", railFps ? "1" : "0", true);
            Os.setenv("ZH_RAIL_GROUPS", railGroups ? "1" : "0", true);
            Os.setenv("ZH_RAIL_MASK", String.valueOf(railMask), true);
            Os.setenv("ZH_TOUCH_BOX_DELAY_MS", String.valueOf(boxDelayMs), true);
            Os.setenv("ZH_TOUCH_PAN_PCT", String.valueOf(panPct), true);
            Os.setenv("ZH_TOUCH_ZOOM_PCT", String.valueOf(zoomPct), true);
        } catch (ErrnoException e) {
            Log.e(TAG, "cannot set the game's environment", e);
        }
        if (!new File(data, "INIZH.big").exists())
            Log.e(TAG, "no INIZH.big in " + data + ": start from the launcher icon, or push the files (android-push-data.ps1)");
        // without it the game runs retail's menus, which the fork's shell code neither lays out nor answers
        if (!new File(data, "overlay").isDirectory())
            Log.e(TAG, "no overlay/ in " + data + ": push build-android.sh's overlay folder (android-push-data.ps1)");
        super.onCreate(savedInstanceState);
    }

    /** SdlGpuFrame.cpp: the game lets go of the surface before SDL releases its window, and claims the new one. */
    private static native void nativeSurfaceGoing();
    private static native void nativeSurfaceBack();

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        return new SDLSurface(context) {
            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                try {
                    nativeSurfaceGoing();
                } catch (UnsatisfiedLinkError e) {
                    Log.w(TAG, "no nativeSurfaceGoing in libmain.so", e);
                }
                super.surfaceDestroyed(holder);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                super.surfaceChanged(holder, format, width, height);
                try {
                    nativeSurfaceBack();
                } catch (UnsatisfiedLinkError e) {
                    Log.w(TAG, "no nativeSurfaceBack in libmain.so", e);
                }
            }
        };
    }

    /**
     * A network match behind another app keeps the process runnable (MatchKeepAliveService). Called by
     * SdlGameEngine.cpp's setMatchKeepAlive over JNI, "(Z)V", from the game's thread, only on a change.
     * Starting from the background needs Android's short grace after the activity left the screen; outside it
     * the start is refused and the match runs on as before.
     */
    public void hapticPulse(int durationMs) {
        try {
            int ms = Math.max(4, Math.min(durationMs, 80));
            Vibrator vibrator = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager manager = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (manager != null)
                    vibrator = manager.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator != null && vibrator.hasVibrator())
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (Throwable ignored) {
        }
    }

    public void setMatchKeepAlive(boolean on) {
        Intent service = new Intent(this, MatchKeepAliveService.class);
        try {
            if (on)
                startForegroundService(service);
            else
                startService(service.setAction(MatchKeepAliveService.ACTION_STOP));
        } catch (RuntimeException e) {
            // ForegroundServiceStartNotAllowedException, or a background start of the stop with no service running
            Log.w(TAG, "match keep-alive " + (on ? "on" : "off") + " refused", e);
        }
    }

    /** SDL3 is linked into libmain.so, so there is no libSDL3.so to load first. */
    @Override
    protected String[] getLibraries() {
        return new String[] { "main" };
    }

    /**
     * The game's words in the phone's language until the player picks one: null once Options.ini holds a
     * TextLanguage line, so that choice wins. Names are CommandLine.cpp parseTextLanguage's; any other language
     * plays English. The app's own screens follow the same locale through values-tr.
     */
    private String deviceLanguage(File options) {
        if (options.isFile()) {
            try {
                for (String line : java.nio.file.Files.readAllLines(options.toPath(), java.nio.charset.StandardCharsets.ISO_8859_1))
                    if (line.trim().regionMatches(true, 0, "TextLanguage", 0, 12))
                        return null;
            } catch (java.io.IOException e) {
                return null; // unreadable: leave the language to the game
            }
        }
        switch (getResources().getConfiguration().getLocales().get(0).getLanguage()) {
            case "tr": return "turkish";
            case "de": return "german";
            case "uk": return "ukrainian";
            case "ru": return "russian";
            case "fr": return "french";
            case "ar": return "arabic";
            default: return "english";
        }
    }

    @Override
    protected String[] getArguments() {
        File data = dataFolder();
        ArrayList<String> arguments = new ArrayList<>();
        arguments.add("-root");
        arguments.add(data.getAbsolutePath());
        File overlay = new File(data, "overlay");
        if (overlay.isDirectory()) {
            arguments.add("-overlay");
            arguments.add(overlay.getAbsolutePath());
        }
        String language = deviceLanguage(new File(new File(data, LauncherActivity.USER_DATA), "Options.ini"));
        if (language != null) {
            arguments.add("-language");
            arguments.add(language);
        }
        // Selected mods from the launcher (repeatable -mod <path>, preserving spaces in folder/file names)
        ArrayList<String> mods = getIntent() != null ? getIntent().getStringArrayListExtra("mods") : null;
        if (mods != null) {
            for (String modPath : mods) {
                if (modPath != null && !modPath.isEmpty()) {
                    arguments.add("-mod");
                    arguments.add(modPath);
                }
            }
        }
        // a test run's own switches: adb shell am start -n <package>/<activity> --es args "-autoskirmish 2"
        String extra = getIntent() != null ? getIntent().getStringExtra("args") : null;
        if (extra != null && !extra.trim().isEmpty())
            arguments.addAll(Arrays.asList(extra.trim().split("\\s+")));
        return arguments.toArray(new String[0]);
    }
}
