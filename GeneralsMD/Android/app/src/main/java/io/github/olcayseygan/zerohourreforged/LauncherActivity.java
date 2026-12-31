package io.github.olcayseygan.zerohourreforged;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.libsdl.app.R;

/**
 * The launcher's jobs on the phone (docs/plans/ANDROID-PORT.md, "Masaüstü başlatıcısının işleri Android'de"),
 * in the one APK, before the game: the previous run's crash report, sent only when the player says so; a newer
 * APK from the signed channel, offered to the system installer; on the first run the game's own .big files,
 * from the PC launcher over Wi-Fi or from a folder; and the fork's own data in step with this APK's version from
 * the channel (GameData). Then the home screen, as the desktop launcher's menu: PLAY, the newer APK's UPDATE
 * beside it when there is one (never forced), ONLINE on a picked game server; offline only PLAY. Laid out in the touch unit of ANDROID-TOUCH-MENUS.md: title top left, the main key bottom
 * right, the secondary one bottom left.
 */
public class LauncherActivity extends Activity implements Transfer.Listener, GameData.Listener, QrScanner.Listener {
    static final String ACTION_INSTALL_STATUS = "io.github.olcayseygan.zerohourreforged.INSTALL_STATUS";
    private static final int PICK_FOLDER = 1, CAMERA = 2, NOTIFICATIONS = 3;
    static final String USER_DATA ="Command and Conquer Generals Zero Hour Data";

    private Look look;
    private SharedPreferences prefs;
    private File root;
    private FrameLayout screen;
    private LinearLayout panel;
    private int insetLeft, insetTop, insetRight, insetBottom, screenWidth;
    private long installedCode;
    private String installedVersion = "unknown";

    // update check, started at once and waited for after the crash question; the list it read, for the game data
    private volatile JSONObject list;
    private volatile boolean updateChecked;
    private volatile Channel.Update update;
    private boolean waitingForUpdate;

    // scan screen
    private QrScanner scanner;
    private TextureView preview;
    private Look.Key scanKey;
    private TextView scanStatus, folderNote;
    private LinearLayout addressRow;
    private EditText address;

    // all-files access, for the folder under Documents; remembered to see it granted in onResume
    private boolean documentsBefore;
    // one log share at a time: the zip is written off the UI thread
    private boolean sharingLogs;

    // progress screen
    private Transfer transfer;
    private TextView status, speed, total, now, percent, hint, zeroHourState, generalsState, shaState;
    private Look.Meter overall, zeroHourBar, generalsBar, shaBar;
    private Look.Hero hero;
    private Look.Key cancelKey, playKey;
    private boolean failed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Back from the home screen to a game that is still running: no checks, no screen.
        if (ZeroHourActivity.running && !ACTION_INSTALL_STATUS.equals(getIntent().getAction())) {
            startGame();
            return;
        }
        prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        root = ZeroHourActivity.dataFolder(this);
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            installedCode = info.getLongVersionCode();
            installedVersion = info.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            installedCode = Long.MAX_VALUE;
        }
        android.graphics.Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        screenWidth = Math.max(bounds.width(), bounds.height());
        look = new Look(Math.min(bounds.width(), bounds.height()));
        screen = new FrameLayout(this);
        screen.setBackground(look.backdrop());
        screen.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                insetLeft = cut.left;
                insetTop = cut.top;
                insetRight = cut.right;
                insetBottom = cut.bottom;
                placePanel();
                return insets;
            }
        });
        setContentView(screen);
        immersive();

        if (ACTION_INSTALL_STATUS.equals(getIntent().getAction())) {
            installStatus(getIntent());
            return;
        }
        if (Channel.channelUrl(this) != null) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    list = Channel.read(LauncherActivity.this);
                    update = Channel.check(LauncherActivity.this, list, installedCode);
                    updateChecked = true;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            leaveSplash();
                            // LATER was pressed before the answer came: the home screen learns of it now
                            if (homeShown && panel != null)
                                home();
                        }
                    });
                }
            }, "zh-update").start();
        } else {
            updateChecked = true;
        }
        documentsBefore = ZeroHourActivity.documentsAllowed();
        askCrash();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (ACTION_INSTALL_STATUS.equals(intent.getAction()))
            installStatus(intent);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus)
            immersive();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (scanner != null)
            scanner.stop();
        if (battle != null)
            battle.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (scanner != null && preview != null && preview.getVisibility() == View.VISIBLE)
            scanner.start();
        if (battle != null)
            battle.resume();
        // Back from the All files access screen: the move into Documents/ZhReforged runs now, and the
        // current screen is rebuilt with the updated folder.
        boolean documents = ZeroHourActivity.documentsAllowed();
        if (panel != null && documents && !documentsBefore) {
            root = ZeroHourActivity.dataFolder(this);
            if (homeShown)
                home();
            else if (scanShown)
                files();
            else if (modsShown)
                showMods();
        }
        documentsBefore = documents;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (addressRow != null && addressRow.getVisibility() == View.VISIBLE) {
            addressRow.setVisibility(View.GONE);
            return;
        }
        if (settingsShown) {
            home();
            return;
        }
        if (transfer != null)
            transfer.cancelled = true;
        if (data != null)
            data.cancelled = true;
        finish();
    }

    private void immersive() {
        getWindow().setDecorFitsSystemWindows(false);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    // ---------------------------------------------------------------------------------- the steps

    /** 1. The previous run's crash, if the crash service is known and this crash was not answered yet. */
    private void askCrash() {
        final File crash = new File(new File(root, USER_DATA), Channel.CRASH_FILE);
        final String url = Channel.crashUrl(this);
        if (url == null || !crash.isFile() || crash.lastModified() <= prefs.getLong("crashSeen", 0)) {
            askUpdate();
            return;
        }
        message(getString(R.string.zh_crash_title), getString(R.string.zh_crash_body),
            getString(R.string.zh_dont_send), new Runnable() {
                @Override
                public void run() {
                    prefs.edit().putLong("crashSeen", crash.lastModified()).apply();
                    askUpdate();
                }
            },
            getString(R.string.zh_send), new Runnable() {
                @Override
                public void run() {
                    prefs.edit().putLong("crashSeen", crash.lastModified()).apply();
                    final String report = Channel.crashReport(crash.getParentFile(), installedVersion);
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            Channel.sendCrash(url, report);
                        }
                    }, "zh-crash").start();
                    askUpdate();
                }
            });
    }

    /**
     * 2. A newer APK, once the check started in onCreate has answered (a few seconds at most), behind the splash.
     * The splash stays SPLASH_MIN_MS even when the answer is already in, so it reads as an opening, not a flicker.
     */
    private void askUpdate() {
        waitingForUpdate = true;
        showSplash(getString(R.string.zh_update_searching), () -> {
            waitingForUpdate = false;
            files();
        });
        screen.postDelayed(this::leaveSplash, SPLASH_MIN_MS);
    }

    /** The check never stops the player: a newer APK is only offered on the home screen, beside PLAY. */
    private void leaveSplash() {
        if (waitingForUpdate && updateChecked && android.os.SystemClock.uptimeMillis() - splashSince >= SPLASH_MIN_MS) {
            waitingForUpdate = false;
            files();
        }
    }

    private static final long SPLASH_MIN_MS = 1500;
    private static final String SPLASH_NAME = "ZERO HOUR", SPLASH_TAG = "REFORGED";
    // the shield's box inside the 432 px adaptive-icon foreground, scaled to whichever density decodes
    private static final int LOGO_SOURCE = 432;
    private static final android.graphics.Rect LOGO_CROP = new android.graphics.Rect(95, 100, 337, 332);
    private Look.Splash splash;
    private Look.Key splashLater;
    private long splashSince;

    /**
     * The full-screen opening (Look.Splash) with this step's line; one splash carries the update check and the data
     * check, only its line changes. LATER at the bottom right while there is something to skip (later != null).
     */
    private void showSplash(String line, final Runnable later) {
        if (splash == null || splash.getParent() == null) {
            if (scanner != null) {
                scanner.stop();
                scanner = null;
            }
            screen.removeAllViews();
            panel = null;
            battle = null;
            frost = null;
            android.graphics.Bitmap logo = android.graphics.BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher_foreground);
            android.graphics.Rect crop = new android.graphics.Rect(
                LOGO_CROP.left * logo.getWidth() / LOGO_SOURCE, LOGO_CROP.top * logo.getHeight() / LOGO_SOURCE,
                LOGO_CROP.right * logo.getWidth() / LOGO_SOURCE, LOGO_CROP.bottom * logo.getHeight() / LOGO_SOURCE);
            splash = look.new Splash(this, logo, crop, SPLASH_NAME, SPLASH_TAG, "v" + installedVersion);
            screen.addView(splash, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            splashLater = look.key(this, getString(R.string.zh_later), false, false);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(Look.KEY),
                Gravity.BOTTOM | Gravity.END);
            p.rightMargin = sideInset(insetRight);
            p.bottomMargin = look.px(PAD_FOOT + Look.GAP); // clear of the splash's frame lines
            screen.addView(splashLater, p);
            splashSince = android.os.SystemClock.uptimeMillis();
        }
        splash.setLine(line);
        splashLater.setVisibility(later != null ? View.VISIBLE : View.GONE);
        splashLater.setOnClickListener(later != null ? v -> later.run() : null);
    }

    private void downloadUpdate(final Channel.Update u) {
        message(getString(R.string.zh_update_title), getString(R.string.zh_downloading, u.version), null, null, null, null);
        final Look.Meter bar = look.new Meter(this, Look.EDGE_LIT);
        panel.addView(bar, panel.getChildCount() - 2, row(LinearLayout.LayoutParams.MATCH_PARENT, 14, 12));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final File apk = Channel.download(LauncherActivity.this, u, new Channel.Progress() {
                    @Override
                    public void onBytes(final long done, final long all) {
                        bar.post(new Runnable() {
                            @Override
                            public void run() {
                                bar.set(done / (float) all);
                            }
                        });
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        if (apk == null && u.refused == 403)
                            offerSite(u);
                        else if (apk == null || !Channel.install(LauncherActivity.this, apk))
                            updateFailed();
                        // else the installer answers through ACTION_INSTALL_STATUS
                    }
                });
            }
        }, "zh-apk").start();
    }

    /**
     * The site keeps the Android builds to its testers and refuses the channel folder to the app (403), so the file
     * comes through the site's own download, signed in, in the browser; Android then installs it the usual way.
     */
    private void offerSite(Channel.Update u) {
        final String url = Channel.siteDownload(this, u);
        if (url == null) {
            updateFailed();
            return;
        }
        message(getString(R.string.zh_update_title), getString(R.string.zh_update_site), getString(R.string.zh_later), this::home,
            getString(R.string.zh_open_site), () -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
                } catch (android.content.ActivityNotFoundException e) {
                    // no browser: the game still plays
                }
                home();
            });
    }

    private void installStatus(Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            if (confirm != null && pinToInstaller(confirm)) {
                startActivity(confirm);
                return;
            }
        }
        // Success replaces this process; anything that comes back here did not install.
        if (status != PackageInstaller.STATUS_SUCCESS)
            updateFailed();
    }

    /**
     * This activity is exported, so any app can hand it an INSTALL_STATUS intent with an EXTRA_INTENT of its own
     * choosing. Launch it only when it resolves to the system package installer (the one holder of the privileged
     * INSTALL_PACKAGES permission), pinned to that component, with no URI grants and no selector riding along.
     */
    private boolean pinToInstaller(Intent confirm) {
        PackageManager pm = getPackageManager();
        confirm.setSelector(null);
        confirm.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        android.content.pm.ResolveInfo ri = pm.resolveActivity(confirm, 0);
        if (ri == null || ri.activityInfo == null)
            return false;
        String pkg = ri.activityInfo.packageName;
        if ((ri.activityInfo.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
            || pm.checkPermission("android.permission.INSTALL_PACKAGES", pkg) != PackageManager.PERMISSION_GRANTED)
            return false;
        confirm.setComponent(new android.content.ComponentName(pkg, ri.activityInfo.name));
        return true;
    }

    private void updateFailed() {
        if (prefs == null)
            return;
        message(getString(R.string.zh_update_title), getString(R.string.zh_err_update), null, null,
            getString(R.string.zh_play), this::home);
    }

    /** 3. The game files: present, or the scan screen. */
    private void files() {
        if (Transfer.complete(root, prefs))
            syncData();
        else
            showScan();
    }

    private void startGame() {
        startGame(null);
    }

    /** Starts the game, on the online login of that server when online is the server's switches. */
    private void startGame(String online) {
        launchArgs = online;
        // Once, before the first game: the notice a network match shows while it plays on behind another app
        // (MatchKeepAliveService). Refused, the match still plays on; only the notice is hidden.
        if (prefs != null && !prefs.getBoolean("askedNotifications", false)
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("askedNotifications", true).apply();
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTIFICATIONS);
            return;
        }
        Intent game = new Intent(this, ZeroHourActivity.class);
        String args = testArgs();
        if (online != null)
            args = args != null ? args + " " + online : online;
        if (args != null)
            game.putExtra("args", args);
        ArrayList<String> modPaths = enabledModPaths();
        if (!modPaths.isEmpty())
            game.putStringArrayListExtra("mods", modPaths);
        startActivity(game);
        finish();
    }

    /** A test run's own switches (adb shell am start ... --es args "-autoskirmish 2"); such a run skips the home screen. */
    private String testArgs() {
        return getIntent() != null ? getIntent().getStringExtra("args") : null;
    }

    // ---------------------------------------------------------------------------------- home

    private String launchArgs;
    private boolean homeShown;
    private boolean scanShown;
    private boolean settingsShown;
    // the footage behind every panel, clear round it and blurred under it (its Frost)
    private Battle battle;
    private volatile List<Servers.Server> servers;
    private volatile boolean serversAsked;
    private Servers.Server server;

    /**
     * 5. Home, once the files and the data are in, as the desktop launcher's menu: PLAY always, offline too; with a
     * connection the newer APK's UPDATE beside it when there is one, else ONLINE on the server named under it, which
     * opens the server list. An old build is refused by every game server, so ONLINE waits for the update.
     */
    private void home() {
        if (testArgs() != null) {
            startGame();
            return;
        }
        if (list != null && update == null && !serversAsked) {
            serversAsked = true;
            new Thread(() -> {
                List<Servers.Server> found = Servers.load(LauncherActivity.this);
                runOnUiThread(() -> {
                    servers = found;
                    serversAnswered = true;
                    if (homeShown && panel != null)
                        home();
                });
            }, "zh-servers").start();
        }
        newPanel(getString(R.string.zh_app_name),
            "v" + installedVersion + " · " + getString(list == null ? R.string.zh_offline : update != null ? R.string.zh_update_out : R.string.zh_up_to_date));
        homeShown = true;
        panelFits = true;
        placePanel();
        LinearLayout blocks = new LinearLayout(this);
        blocks.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(blocks);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        if (update != null)
            blocks.addView(homeBlock(getString(R.string.zh_update_title),
                getString(R.string.zh_update_body, update.version, Transfer.size(update.size)), null,
                getString(R.string.zh_update), true, () -> downloadUpdate(update)), homeRow());

        blocks.addView(homeBlock(getString(R.string.zh_offline_title), getString(R.string.zh_offline_modes), null,
            getString(R.string.zh_start), true, this::startGame), homeRow());

        // An old build is refused by every game server, and without internet there is none to reach.
        boolean onlineOpen = list != null && update == null;
        View line = onlineOpen ? serverLine() : null;
        String why = list == null ? getString(R.string.zh_offline) : update != null ? getString(R.string.zh_online_needs_update) : null;
        LinearLayout online = homeBlock(getString(R.string.zh_online_title), why != null ? why : getString(R.string.zh_online_modes), line,
            getString(R.string.zh_connect), true, () -> {
                if (server == null)
                    return;
                prefs.edit().putString("onlineServer", server.name).apply();
                startGame(Servers.launchArguments(server));
            });
        ((Look.Key) online.getTag()).setEnabled(onlineOpen && server != null);
        blocks.addView(online, homeRow());

        blocks.addView(homeBlock(getString(R.string.zh_mods_title), modsSummary(), null,
            getString(R.string.zh_mods_choose), false, this::openMods), homeRow());

        blocks.addView(homeBlock("SETTINGS & HUD", settingsSummary(), null,
            "CUSTOMIZE", false, this::showSettings), homeRow());

        blocks.addView(homeBlock(getString(R.string.zh_logs_title), getString(R.string.zh_logs_body), null,
            getString(R.string.zh_logs_share), false, this::shareLogs), homeRow());

        // All files access: with it the game's folder is Documents/ZhReforged, so the player's data,
        // mods, settings and saves survive an uninstall; the game plays without it from its own folder.
        if (!ZeroHourActivity.documentsAllowed()) {
            SharedPreferences modsPrefs = getSharedPreferences("mods_prefs", MODE_PRIVATE);
            boolean shownFirstLaunch = modsPrefs.getBoolean("files_access_prompt_shown", false);
            if (!shownFirstLaunch) {
                new android.app.AlertDialog.Builder(this)
                    .setTitle("All files access needed")
                    .setMessage("Mods and game files are stored in Documents/ZhReforged. " +
                        "Please grant \"All files access\" in system settings to enable mod browsing and ensure your saved games survive uninstallation.")
                    .setPositiveButton("Open Settings", (dialog, which) -> askDocuments())
                    .setNegativeButton("Later", null)
                    .setCancelable(true)
                    .show();
                modsPrefs.edit().putBoolean("files_access_prompt_shown", true).apply();
            }
            blocks.addView(homeBlock(getString(R.string.zh_storage_title), getString(R.string.zh_storage_body), null,
                getString(R.string.zh_storage_grant), false, this::askDocuments), homeRow());
        }

        blocks.addView(creditsBlock(), homeRow());
    }

    /** Opens Android's All files access screen for this app, where the player flips the switch. */
    private void askDocuments() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (ActivityNotFoundException again) {
                // no such screen: the app keeps its own folder
            }
        }
    }

    /**
     * Zips the game's logs, Options.ini, this app's own system log, its settings and the device, saves the
     * zip in Downloads and opens the share sheet. Without READ_LOGS Android hands a process only its own
     * log lines, so nothing of other apps goes in.
     */
    private void shareLogs() {
        if (sharingLogs)
            return;
        sharingLogs = true;
        final String name = "zh-logs-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".zip";
        new Thread(() -> {
            Uri shared = null;
            try {
                File zip = new File(getCacheDir(), name);
                writeLogsZip(zip);
                shared = publishToDownloads(zip, name);
                // one for the phone's own file manager, when the folder is public
                if (ZeroHourActivity.documentsAllowed()) {
                    try (OutputStream out = new FileOutputStream(new File(root, zip.getName()));
                         InputStream in = new FileInputStream(zip)) {
                        copy(in, out);
                    } catch (IOException e) {
                        // the Downloads copy is still there
                    }
                }
                zip.delete();
            } catch (IOException e) {
                android.util.Log.w(Servers.TAG, "log share failed", e);
            }
            final Uri uri = shared;
            runOnUiThread(() -> {
                sharingLogs = false;
                if (uri == null) {
                    Toast.makeText(this, R.string.zh_logs_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(ZIP_TYPE);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.zh_app_name) + " logs");
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(send, getString(R.string.zh_logs_share)));
            });
        }, "zh-logs").start();
    }

    private static final String ZIP_TYPE = "application/zip";

    private void writeLogsZip(File zip) throws IOException {
        File userData = new File(root, USER_DATA);
        try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zip)))) {
            File[] logs = new File(userData, "Logs").listFiles();
            if (logs != null) {
                for (File log : logs) {
                    if (log.isFile())
                        addToZip(out, log, "Logs/" + log.getName());
                }
            }
            File options = new File(userData, "Options.ini");
            if (options.isFile())
                addToZip(out, options, "Options.ini");

            Process logcat = new ProcessBuilder("logcat", "-d", "-v", "time").redirectErrorStream(true).start();
            out.putNextEntry(new ZipEntry("logcat.txt"));
            copy(logcat.getInputStream(), out);
            out.closeEntry();
            logcat.destroy();

            StringBuilder settings = new StringBuilder();
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet())
                settings.append(entry.getKey()).append(" = ").append(entry.getValue()).append('\n');
            addBytes(out, "prefs.txt", settings.toString());

            addBytes(out, "info.txt", "package " + getPackageName() + "\n"
                + "version " + installedVersion + " (" + installedCode + ")\n"
                + "device " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " sdk " + android.os.Build.VERSION.SDK_INT + "\n"
                + "root " + root.getAbsolutePath() + "\n");
        }
    }

    private static void addBytes(ZipOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static void addToZip(ZipOutputStream out, File file, String name) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            out.putNextEntry(new ZipEntry(name));
            copy(in, out);
            out.closeEntry();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        for (int n; (n = in.read(buffer)) > 0; )
            out.write(buffer, 0, n);
    }

    /** Puts the zip in Downloads and returns the URI the share sheet hands out, or null when Android refused. */
    private Uri publishToDownloads(File zip, String name) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, ZIP_TYPE);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null)
            return null;
        try (OutputStream out = getContentResolver().openOutputStream(uri);
             InputStream in = new FileInputStream(zip)) {
            copy(in, out);
        }
        return uri;
    }

    private LinearLayout.LayoutParams homeRow() {
        return row(ViewGroup.LayoutParams.MATCH_PARENT, -1, HOME_GAP);
    }

    private static final float HOME_GAP = 14, BLOCK_PAD = 16, BLOCK_KEY_WIDTH = 132;

    /**
     * One way to play as a box of its own: its name and what it holds on the left, its key on the right, and under
     * them an extra row (the server) when there is one. The keys say different verbs, START and CONNECT, so the
     * two boxes never read as the same PLAY.
     */
    private LinearLayout homeBlock(String title, String about, View extra, String keyLabel, boolean primary, Runnable action) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(look.px(BLOCK_PAD), look.px(BLOCK_PAD), look.px(BLOCK_PAD), look.px(BLOCK_PAD));
        block.setBackground(look.outline(Look.FRAME));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(look.caps(this, title, 20, Look.WHITE), wrap());
        TextView aboutText = look.text(this, about, Look.BODY, Look.MUTED, false);
        aboutText.setSingleLine(false);
        aboutText.setMaxLines(2);
        words.addView(aboutText, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));
        top.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Look.Key key = look.key(this, keyLabel, primary, false);
        key.setOnClickListener(v -> action.run());
        // narrower than a foot's primary key, so the box's words keep one line
        LinearLayout.LayoutParams keyParams = new LinearLayout.LayoutParams(look.px(BLOCK_KEY_WIDTH), look.px(Look.KEY));
        keyParams.leftMargin = look.px(Look.GAP * 2);
        top.addView(key, keyParams);
        block.setTag(key); // the caller enables or dims it
        block.addView(top);
        if (extra != null)
            block.addView(extra, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.KEY, 12));
        return block;
    }

    /** Credits box at the bottom of the launcher home screen. */
    private LinearLayout creditsBlock() {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(look.px(BLOCK_PAD), look.px(BLOCK_PAD), look.px(BLOCK_PAD), look.px(BLOCK_PAD));
        block.setBackground(look.outline(Look.FRAME));
        block.addView(look.caps(this, getString(R.string.zh_credits_title), 16, Look.ACTIVE), wrap());
        TextView body = look.text(this, getString(R.string.zh_credits_body), Look.SMALL, Look.MUTED, false);
        body.setSingleLine(false);
        block.addView(body, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        return block;
    }

    /** The server ONLINE starts: its name, players and ping, or why there is none; a tap opens the list. */
    private View serverLine() {
        List<Servers.Server> known = servers;
        if (known != null && (server == null || !known.contains(server)))
            server = Servers.pick(known, prefs.getString("onlineServer", null));
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(look.px(16), 0, look.px(16), 0);
        line.setBackground(look.outline(server != null ? Look.EDGE : Look.FRAME));
        line.addView(look.caps(this, getString(R.string.zh_server), Look.SMALL, Look.ACTIVE), wrap());
        String text = known == null && !serversAnswered ? getString(R.string.zh_servers_asking)
            : server == null ? getString(R.string.zh_servers_none)
            : serverText(server);
        TextView label = look.text(this, text, Look.BODY, server != null ? Look.WHITE : Look.MUTED, false);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        p.leftMargin = look.px(16);
        line.addView(label, p);
        if (known != null && !known.isEmpty()) {
            line.addView(look.text(this, "›", 28, Look.EDGE_LIT, true), wrap());
            line.setOnClickListener(v -> showServers());
        }
        return line;
    }

    private volatile boolean serversAnswered;

    private String serverText(Servers.Server s) {
        String ping = s.ping >= 0 ? getString(R.string.zh_ping, s.ping) : getString(R.string.zh_no_answer);
        String region = s.region.isEmpty() ? "" : " · " + s.region;
        return s.name + region + " · " + getResources().getQuantityString(R.plurals.zh_players, s.players, s.players) + " · " + ping;
    }

    // ---------------------------------------------------------------------------------- settings & hud

    static final String PREF_SHADER_CACHE = "pref_shader_cache";
    static final String PREF_SHADOW_MODE = "pref_shadow_mode";
    static final String PREF_CLOUD_SHADOWS = "pref_cloud_shadows";
    static final String PREF_WRECK_LIMIT = "pref_wreck_limit";
    static final String PREF_RENDER_LINES = "pref_render_lines";
    static final String PREF_PRELOAD_MODE = "pref_preload_mode";
    static final String PREF_PARTICLE_CAP = "pref_particle_cap";
    static final String PREF_GPU_OCEAN = "pref_gpu_ocean";
    static final String PREF_HEALTHBAR_CULL = "pref_healthbar_cull";
    static final String PREF_DYNAMIC_LOD = "pref_dynamic_lod";
    static final String PREF_PRESENT_MODE = "pref_present_mode";
    static final String PREF_FPS_CAP = "pref_fps_cap";
    static final String PREF_MIP_BIAS = "pref_mip_bias";
    static final String PREF_RAIL_ENABLED = "pref_rail_enabled";
    static final String PREF_RAIL_SIDE = "pref_rail_side";
    static final String PREF_RAIL_COLS = "pref_rail_cols";
    static final String PREF_RAIL_SCALE = "pref_rail_scale";
    static final String PREF_RAIL_ALPHA = "pref_rail_alpha";
    static final String PREF_RAIL_HAPTICS = "pref_rail_haptics";
    static final String PREF_RAIL_FPS = "pref_rail_fps";
    static final String PREF_RAIL_GROUPS = "pref_rail_groups";
    static final String PREF_RAIL_MASK = "pref_rail_mask";
    static final String PREF_SMOKE_SORT_QUANT = "pref_smoke_sort_quant";
    static final String PREF_RAIL_ALPHA_PCT = "pref_rail_alpha_pct";
    static final String PREF_RAIL_SCALE_PCT = "pref_rail_scale_pct";
    static final String PREF_TOUCH_BOX_DELAY = "pref_touch_box_delay";
    static final String PREF_TOUCH_PAN_PCT = "pref_touch_pan_pct";
    static final String PREF_TOUCH_ZOOM_PCT = "pref_touch_zoom_pct";
    private static final String PREF_LAST_BENCH_NAME = "pref_last_bench_name";
    private static final String PREF_LAST_BENCH_FRAMES = "pref_last_bench_frames";
    private static final String PREF_LAST_BENCH_TS = "pref_last_bench_ts";
    private static final int RAIL_ALL_MASK = 0xFFFFF;

    private static final int[] RENDER_LINES_OPTS = { 540, 720, 810, 1080 };
    private static final int[] PARTICLE_CAP_OPTS = { 400, 800, 1200 };
    private static final String[] PRELOAD_LABELS = { "Instant (0s)", "Fast (6s Factions)", "Balanced (12s Factions)", "Full (15s All)" };
    private static final String[] PRESENT_MODE_OPTS = { "auto", "immediate", "vsync" };
    private static final String[] PRESENT_MODE_LABELS = { "Auto (Mailbox)", "Immediate (Max FPS)", "VSync (Cool)" };
    private static final int[] FPS_CAP_OPTS = { 60, 90, 120, 0, 30 };
    private static final String[] FPS_CAP_LABELS = { "60 FPS", "90 FPS", "120 FPS", "Unlocked", "30 FPS (Cool)" };
    private static final String[] MIP_BIAS_OPTS = { "0.0", "0.5", "1.0" };
    private static final String[] MIP_BIAS_LABELS = { "Sharp (0.0)", "Balanced (+0.5)", "Perf (+1.0)" };
    private static final String[] RAIL_SCALE_OPTS = { "small", "medium", "large" };
    private static final String[] RAIL_SCALE_LABELS = { "Small", "Medium", "Large" };
    private static final String[] RAIL_ALPHA_OPTS = { "low", "medium", "high" };
    private static final String[] RAIL_ALPHA_LABELS = { "Low", "Medium", "High" };
    private static final String[] RAIL_SHORTCUT_NAMES = {
        "BOX Select", "ATK Move", "FRC Fire", "STP Stop", "SCT Scatter",
        "WPT Waypoint", "WRK Worker", "TYP Type", "ALL Units", "HOM Base",
        "V1 Mark 1", "V2 Mark 2", "5x Queue", "GRD Guard", "PAU Pause",
        "G1 Group 1", "G2 Group 2", "G3 Group 3", "G4 Group 4", "G5 Group 5"
    };

    private String settingsSummary() {
        if (prefs == null)
            return "720p · Fast Load · Rail: Left (1-Col)";
        int lines = prefs.getInt(PREF_RENDER_LINES, 720);
        int preload = prefs.getInt(PREF_PRELOAD_MODE, 1);
        String preloadShort = preload == 0 ? "Instant Load" : preload == 1 ? "Fast Load" : preload == 2 ? "Balanced Load" : "Full Load";
        boolean railOn = prefs.getBoolean(PREF_RAIL_ENABLED, true);
        String railDesc;
        if (!railOn) {
            railDesc = "Rail: Off";
        } else {
            String side = "right".equals(prefs.getString(PREF_RAIL_SIDE, "left")) ? "Right" : "Left";
            int cols = prefs.getInt(PREF_RAIL_COLS, 1);
            railDesc = "Rail: " + side + " (" + cols + "-Col)";
        }
        return lines + "p · " + preloadShort + " · " + railDesc;
    }

    private void showSettings() {
        newPanel("SETTINGS & HUD", "Performance, loading & customizable Mobile Classic rail");
        settingsShown = true;

        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(rows);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ((LinearLayout.LayoutParams) scroll.getLayoutParams()).topMargin = look.px(10);

        // --- 1-Tap Performance Presets ---
        rows.addView(look.caps(this, "1-TAP PERFORMANCE PRESETS", Look.SMALL, Look.ACTIVE), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));
        LinearLayout presetRow1 = new LinearLayout(this);
        presetRow1.setOrientation(LinearLayout.HORIZONTAL);
        presetRow1.addView(presetChip("BATTERY", "540p · 30 FPS · Decals", () -> applyPreset(540, 30, "vsync", "1.0", 400, 1, 1, false, 25)), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 6), 1));
        presetRow1.addView(new View(this), new LinearLayout.LayoutParams(look.px(Look.GAP), 1));
        presetRow1.addView(presetChip("BALANCED", "720p · 60 FPS · Decals", () -> applyPreset(720, 60, "auto", "0.0", 800, 1, 1, true, 100)), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 6), 1));
        rows.addView(presetRow1, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        LinearLayout presetRow2 = new LinearLayout(this);
        presetRow2.setOrientation(LinearLayout.HORIZONTAL);
        presetRow2.addView(presetChip("MAX FPS", "720p · 120 FPS · No Shd", () -> applyPreset(720, 120, "auto", "0.5", 400, 1, 0, false, 25)), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 6), 1));
        presetRow2.addView(new View(this), new LinearLayout.LayoutParams(look.px(Look.GAP), 1));
        presetRow2.addView(presetChip("ULTRA", "1080p · 60 FPS · Full Shd", () -> applyPreset(1080, 60, "auto", "0.0", 1200, 2, 2, true, 150)), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 6), 1));
        rows.addView(presetRow2, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, Look.GAP));

        // --- Performance & Loading ---
        rows.addView(look.caps(this, "PERFORMANCE & LOADING", Look.SMALL, Look.ACTIVE), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 14));

        rows.addView(settingCycleRow("Render Resolution", "Lower raises FPS on heavy battles", () -> prefs.getInt(PREF_RENDER_LINES, 720) + "p", () -> {
            int cur = prefs.getInt(PREF_RENDER_LINES, 720);
            int idx = 1;
            for (int i = 0; i < RENDER_LINES_OPTS.length; i++)
                if (RENDER_LINES_OPTS[i] == cur) idx = i;
            prefs.edit().putInt(PREF_RENDER_LINES, RENDER_LINES_OPTS[(idx + 1) % RENDER_LINES_OPTS.length]).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Shader Cache", "Reuse compiled shaders between launches",
            () -> prefs.getBoolean(PREF_SHADER_CACHE, true), "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_SHADER_CACHE, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        final String[] shadowModes = { "Off", "Decals only", "Game settings" };
        rows.addView(settingCycleRow("Shadows", "Decals reduce the cost of unit shadows", () ->
            shadowModes[Math.max(0, Math.min(2, prefs.getInt(PREF_SHADOW_MODE, 2)))], () ->
            prefs.edit().putInt(PREF_SHADOW_MODE, (prefs.getInt(PREF_SHADOW_MODE, 2) + 1) % 3).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        rows.addView(settingToggleRow("Cloud Shadows", "Allow moving cloud shadows from game settings",
            () -> prefs.getBoolean(PREF_CLOUD_SHADOWS, true), "ALLOW", "OFF",
            v -> prefs.edit().putBoolean(PREF_CLOUD_SHADOWS, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        final int[] wreckLimits = { 0, 25, 50, 100, 150 };
        rows.addView(settingCycleRow("Retained Wreck Limit", "Old visual wrecks clear away in Reforged graphics", () ->
            String.valueOf(prefs.getInt(PREF_WRECK_LIMIT, 150)), () -> {
            int current = prefs.getInt(PREF_WRECK_LIMIT, 150);
            int next = 0;
            for (int i = 0; i < wreckLimits.length; ++i)
                if (wreckLimits[i] == current) next = (i + 1) % wreckLimits.length;
            prefs.edit().putInt(PREF_WRECK_LIMIT, wreckLimits[next]).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingCycleRow("Match Preload Budget", "Active factions load first; rest stream on demand", () -> {
            int m = prefs.getInt(PREF_PRELOAD_MODE, 1);
            return PRELOAD_LABELS[Math.max(0, Math.min(PRELOAD_LABELS.length - 1, m))];
        }, () -> {
            int m = (prefs.getInt(PREF_PRELOAD_MODE, 1) + 1) % PRELOAD_LABELS.length;
            prefs.edit().putInt(PREF_PRELOAD_MODE, m).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingCycleRow("Particle Cap", "Lower reduces late-game explosion slowdown", () -> String.valueOf(prefs.getInt(PREF_PARTICLE_CAP, 800)), () -> {
            int cur = prefs.getInt(PREF_PARTICLE_CAP, 800);
            int idx = 1;
            for (int i = 0; i < PARTICLE_CAP_OPTS.length; i++)
                if (PARTICLE_CAP_OPTS[i] == cur) idx = i;
            prefs.edit().putInt(PREF_PARTICLE_CAP, PARTICLE_CAP_OPTS[(idx + 1) % PARTICLE_CAP_OPTS.length]).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Water Rendering", "Analytic fixes main menu Reforged flicker on Mali GPU",
            () -> prefs.getBoolean(PREF_GPU_OCEAN, false),
            "GPU FFT", "Analytic (Safe)",
            v -> prefs.edit().putBoolean(PREF_GPU_OCEAN, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Zoom-Out Health-Bar Culling", "Hides undamaged unit bars when zoomed far out",
            () -> prefs.getBoolean(PREF_HEALTHBAR_CULL, true),
            "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_HEALTHBAR_CULL, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Adaptive Dynamic LOD", "Reduces particle detail during heavy drops",
            () -> prefs.getBoolean(PREF_DYNAMIC_LOD, true),
            "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_DYNAMIC_LOD, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Coarse Smoke Sort", "Depth-buckets smoke draws to cut Mali draw calls",
            () -> prefs.getBoolean(PREF_SMOKE_SORT_QUANT, true),
            "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_SMOKE_SORT_QUANT, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingCycleRow("Vulkan Present Mode", "Mailbox cuts latency; VSync keeps thermals cooler", () -> {
            String p = prefs.getString(PREF_PRESENT_MODE, "auto");
            for (int i = 0; i < PRESENT_MODE_OPTS.length; i++)
                if (PRESENT_MODE_OPTS[i].equals(p)) return PRESENT_MODE_LABELS[i];
            return PRESENT_MODE_LABELS[0];
        }, () -> {
            String p = prefs.getString(PREF_PRESENT_MODE, "auto");
            int idx = 0;
            for (int i = 0; i < PRESENT_MODE_OPTS.length; i++)
                if (PRESENT_MODE_OPTS[i].equals(p)) idx = i;
            prefs.edit().putString(PREF_PRESENT_MODE, PRESENT_MODE_OPTS[(idx + 1) % PRESENT_MODE_OPTS.length]).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingCycleRow("Frame Rate Cap", "Cap FPS for cooler thermals or unlock for max smoothness", () -> {
            int c = prefs.getInt(PREF_FPS_CAP, 60);
            for (int i = 0; i < FPS_CAP_OPTS.length; i++)
                if (FPS_CAP_OPTS[i] == c) return FPS_CAP_LABELS[i];
            return FPS_CAP_LABELS[0];
        }, () -> {
            int c = prefs.getInt(PREF_FPS_CAP, 60);
            int idx = 0;
            for (int i = 0; i < FPS_CAP_OPTS.length; i++)
                if (FPS_CAP_OPTS[i] == c) idx = i;
            prefs.edit().putInt(PREF_FPS_CAP, FPS_CAP_OPTS[(idx + 1) % FPS_CAP_OPTS.length]).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingCycleRow("3D Texture Mip Bias", "Higher saves Mali memory bandwidth; UI stays sharp", () -> {
            String b = prefs.getString(PREF_MIP_BIAS, "0.0");
            for (int i = 0; i < MIP_BIAS_OPTS.length; i++)
                if (MIP_BIAS_OPTS[i].equals(b)) return MIP_BIAS_LABELS[i];
            return MIP_BIAS_LABELS[0];
        }, () -> {
            String b = prefs.getString(PREF_MIP_BIAS, "0.0");
            int idx = 0;
            for (int i = 0; i < MIP_BIAS_OPTS.length; i++)
                if (MIP_BIAS_OPTS[i].equals(b)) idx = i;
            prefs.edit().putString(PREF_MIP_BIAS, MIP_BIAS_OPTS[(idx + 1) % MIP_BIAS_OPTS.length]).apply();
        }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        // --- Touch Controls (AoE2HD Style) ---
        rows.addView(look.caps(this, "TOUCH CONTROLS (AoE2HD STYLE)", Look.SMALL, Look.ACTIVE), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 14));

        rows.addView(settingSliderRow("Box Selection Delay", "Hold time before dragging draws a selection box", "ms", 100, 400, 10,
            () -> prefs.getInt(PREF_TOUCH_BOX_DELAY, 250),
            v -> prefs.edit().putInt(PREF_TOUCH_BOX_DELAY, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingSliderRow("Camera Pan Sensitivity", "Speed of single-finger map panning", "%", 50, 200, 5,
            () -> prefs.getInt(PREF_TOUCH_PAN_PCT, 100),
            v -> prefs.edit().putInt(PREF_TOUCH_PAN_PCT, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingSliderRow("Pinch Zoom Sensitivity", "Speed of two-finger pinch zooming", "%", 50, 200, 5,
            () -> prefs.getInt(PREF_TOUCH_ZOOM_PCT, 100),
            v -> prefs.edit().putInt(PREF_TOUCH_ZOOM_PCT, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        // --- Moveable Unified Floating Dropdown HUD ---
        rows.addView(look.caps(this, "FLOATING HUD DROPDOWN", Look.SMALL, Look.ACTIVE), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 14));
        TextView railTip = look.text(this, "Drag :: grip to move anywhere · Tap Keys +/− to fold · Hold G1–G5 or V1/V2 to save", Look.SMALL, Look.MUTED, false);
        railTip.setSingleLine(false);
        rows.addView(railTip, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));

        rows.addView(settingToggleRow("Show Floating Dropdown", "Unified moveable shortcut & control-group panel",
            () -> prefs.getBoolean(PREF_RAIL_ENABLED, true),
            "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_RAIL_ENABLED, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingSliderRow("Dropdown Opacity", "Adjust transparency over the battlefield", "%", 30, 100, 5,
            () -> prefs.getInt(PREF_RAIL_ALPHA_PCT, 85),
            v -> prefs.edit().putInt(PREF_RAIL_ALPHA_PCT, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingSliderRow("Dropdown Size", "Continuous touch target scaling (75–150%)", "%", 75, 150, 5,
            () -> prefs.getInt(PREF_RAIL_SCALE_PCT, 100),
            v -> prefs.edit().putInt(PREF_RAIL_SCALE_PCT, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingCycleRow("Dropdown Columns", "1-column scrollable or compact 2-column grid",
            () -> prefs.getInt(PREF_RAIL_COLS, 1) == 2 ? "2 Columns" : "1 Column",
            () -> {
                int next = prefs.getInt(PREF_RAIL_COLS, 1) == 2 ? 1 : 2;
                prefs.edit().putInt(PREF_RAIL_COLS, next).apply();
            }), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Haptic Feedback", "Vibration tick on taps, drag drop & group save",
            () -> prefs.getBoolean(PREF_RAIL_HAPTICS, true),
            "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_RAIL_HAPTICS, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        rows.addView(settingToggleRow("Live FPS Badge", "Compact frame rate counter in the top-left corner",
            () -> prefs.getBoolean(PREF_RAIL_FPS, true),
            "ON", "OFF",
            v -> prefs.edit().putBoolean(PREF_RAIL_FPS, v).apply()), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        LinearLayout placeRow = new LinearLayout(this);
        placeRow.setOrientation(LinearLayout.HORIZONTAL);
        placeRow.addView(presetChip("PLACE LEFT", "Snap to left edge", () -> {
            prefs.edit().putString(PREF_RAIL_SIDE, "left").apply();
            writeRailLayoutFile(0.0f, 0.14f, false);
            Toast.makeText(this, "Dropdown snapped left", Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 2), 1));
        placeRow.addView(new View(this), new LinearLayout.LayoutParams(look.px(Look.GAP), 1));
        placeRow.addView(presetChip("PLACE RIGHT", "Snap to right edge", () -> {
            prefs.edit().putString(PREF_RAIL_SIDE, "right").apply();
            writeRailLayoutFile(1.0f, 0.14f, false);
            Toast.makeText(this, "Dropdown snapped right", Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 2), 1));
        placeRow.addView(new View(this), new LinearLayout.LayoutParams(look.px(Look.GAP), 1));
        placeRow.addView(presetChip("RESET POS", "Restore default", () -> {
            prefs.edit().putString(PREF_RAIL_SIDE, "left").apply();
            deleteRailLayoutFile();
            Toast.makeText(this, "Dropdown position reset", Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(0, look.px(Look.KEY + 2), 1));
        rows.addView(placeRow, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        // --- Shortcut & Group Buttons (2-column toggle grid) ---
        rows.addView(look.caps(this, "DROPDOWN SHORTCUTS & GROUPS (G1–G5)", Look.SMALL, Look.ACTIVE), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 14));

        for (int i = 0; i < RAIL_SHORTCUT_NAMES.length; i += 2) {
            LinearLayout pair = new LinearLayout(this);
            pair.setOrientation(LinearLayout.HORIZONTAL);
            pair.addView(shortcutChip(i), new LinearLayout.LayoutParams(0, look.px(Look.KEY - 4), 1));
            View gap = new View(this);
            pair.addView(gap, new LinearLayout.LayoutParams(look.px(Look.GAP), 1));
            if (i + 1 < RAIL_SHORTCUT_NAMES.length) {
                pair.addView(shortcutChip(i + 1), new LinearLayout.LayoutParams(0, look.px(Look.KEY - 4), 1));
            } else {
                pair.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
            }
            rows.addView(pair, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, Look.GAP));
        }

        // --- Stress-Test Benchmarks ---
        rows.addView(look.caps(this, "STRESS-TEST BENCHMARKS", Look.SMALL, Look.ACTIVE), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 14));
        String lastBench = readLastBenchmarkSummary();
        if (lastBench != null) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(look.px(14), look.px(10), look.px(14), look.px(10));
            card.setBackground(look.outline(Look.EDGE_LIT));
            card.addView(look.caps(this, "LAST BENCHMARK RESULT", Look.SMALL, Look.EDGE_LIT), wrap());
            TextView detail = look.text(this, lastBench, Look.SMALL, Look.WHITE, false);
            detail.setSingleLine(false);
            card.addView(detail, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));
            rows.addView(card, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        }
        rows.addView(benchmarkRow("MG Stress Test", "129 rapid-fire Humvees, Gattling tanks & infantry", () -> launchBenchmark("android_stress_mg", 900)), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        rows.addView(benchmarkRow("Armor Stress Test", "83 Overlords, Crusaders, Tomahawks & Infernos", () -> launchBenchmark("android_stress_armor", 900)), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
        rows.addView(benchmarkRow("Crowd Stress Test", "169 mixed-army units clashing across waves", () -> launchBenchmark("android_stress_crowd", 1200)), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));

        // --- GPU Driver note ---
        rows.addView(look.caps(this, "GPU DRIVER INFO", Look.SMALL, Look.MUTED), row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 14));
        TextView note = look.text(this, "Custom Turnip drivers are Adreno-only. ARM Mali / MediaTek uses the stock Vulkan driver with built-in engine fixes.", Look.SMALL, Look.MUTED, false);
        note.setSingleLine(false);
        rows.addView(note, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));

        LinearLayout foot = foot();
        addKey(foot, getString(R.string.zh_back), false, false, this::home);
        foot.addView(spacer());
        addKey(foot, "RESET DEFAULTS", false, false, () -> {
            prefs.edit()
                .remove(PREF_SHADER_CACHE)
                .remove(PREF_SHADOW_MODE)
                .remove(PREF_CLOUD_SHADOWS)
                .remove(PREF_WRECK_LIMIT)
                .remove(PREF_RENDER_LINES)
                .remove(PREF_PRELOAD_MODE)
                .remove(PREF_PARTICLE_CAP)
                .remove(PREF_GPU_OCEAN)
                .remove(PREF_HEALTHBAR_CULL)
                .remove(PREF_DYNAMIC_LOD)
                .remove(PREF_PRESENT_MODE)
                .remove(PREF_FPS_CAP)
                .remove(PREF_MIP_BIAS)
                .remove(PREF_RAIL_ENABLED)
                .remove(PREF_RAIL_SIDE)
                .remove(PREF_RAIL_COLS)
                .remove(PREF_RAIL_SCALE)
                .remove(PREF_RAIL_ALPHA)
                .remove(PREF_RAIL_HAPTICS)
                .remove(PREF_RAIL_FPS)
                .remove(PREF_RAIL_GROUPS)
                .remove(PREF_RAIL_MASK)
                .remove(PREF_SMOKE_SORT_QUANT)
                .remove(PREF_RAIL_ALPHA_PCT)
                .remove(PREF_RAIL_SCALE_PCT)
                .remove(PREF_TOUCH_BOX_DELAY)
                .remove(PREF_TOUCH_PAN_PCT)
                .remove(PREF_TOUCH_ZOOM_PCT)
                .apply();
            deleteRailLayoutFile();
            showSettings();
        });
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 12));
    }

    private interface StringSupplier { String get(); }
    private interface BoolSupplier { boolean get(); }
    private interface BoolConsumer { void accept(boolean v); }
    private interface IntSupplier { int get(); }
    private interface IntConsumer { void accept(int v); }

    private void writeRailLayoutFile(float posX, float posY, boolean collapsed) {
        try {
            File f = new File(ZeroHourActivity.dataFolder(this), "rail_layout.cfg");
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            String line = String.format(Locale.US, "%.4f %.4f %d\n", posX, posY, collapsed ? 1 : 0);
            try (FileOutputStream out = new FileOutputStream(f, false)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
        }
    }

    private void deleteRailLayoutFile() {
        try {
            File f = new File(ZeroHourActivity.dataFolder(this), "rail_layout.cfg");
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    private LinearLayout settingSliderRow(String title, String subtitle, String unit, int min, int max, int step, IntSupplier get, IntConsumer set) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(look.px(14), look.px(8), look.px(14), look.px(8));
        r.setBackground(look.outline(Look.FRAME));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(look.text(this, title, Look.BODY, Look.WHITE, true), wrap());
        TextView sub = look.text(this, subtitle, Look.SMALL, Look.MUTED, false);
        sub.setSingleLine(false);
        words.addView(sub, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 2));
        top.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        int cur = Math.max(min, Math.min(max, get.get()));
        TextView badge = look.caps(this, cur + unit, Look.SMALL, Look.EDGE_LIT);
        badge.setPadding(look.px(12), look.px(4), look.px(12), look.px(4));
        badge.setBackground(look.outline(Look.EDGE));
        top.addView(badge, wrap());
        r.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        SeekBar bar = new SeekBar(this);
        int steps = Math.max(1, (max - min) / step);
        bar.setMax(steps);
        bar.setProgress((cur - min) / step);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                int val = min + progress * step;
                badge.setText(val + unit);
                if (fromUser) set.accept(val);
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = look.px(6);
        r.addView(bar, bp);
        return r;
    }

    private LinearLayout settingCycleRow(String title, String subtitle, StringSupplier value, Runnable onCycle) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(look.px(14), look.px(8), look.px(14), look.px(8));
        r.setBackground(look.outline(Look.FRAME));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(look.text(this, title, Look.BODY, Look.WHITE, true), wrap());
        TextView sub = look.text(this, subtitle, Look.SMALL, Look.MUTED, false);
        sub.setSingleLine(false);
        words.addView(sub, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 2));
        r.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView badge = look.caps(this, value.get(), Look.SMALL, Look.EDGE_LIT);
        badge.setPadding(look.px(12), look.px(6), look.px(12), look.px(6));
        badge.setBackground(look.outline(Look.EDGE));
        r.addView(badge, wrap());
        r.setOnClickListener(v -> {
            onCycle.run();
            badge.setText(value.get());
        });
        return r;
    }

    private LinearLayout settingToggleRow(String title, String subtitle, BoolSupplier get, String onLabel, String offLabel, BoolConsumer set) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(look.px(14), look.px(8), look.px(14), look.px(8));
        r.setBackground(look.outline(Look.FRAME));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(look.text(this, title, Look.BODY, Look.WHITE, true), wrap());
        TextView sub = look.text(this, subtitle, Look.SMALL, Look.MUTED, false);
        sub.setSingleLine(false);
        words.addView(sub, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 2));
        r.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        boolean initial = get.get();
        TextView badge = look.caps(this, initial ? onLabel : offLabel, Look.SMALL, initial ? Look.ACTIVE : Look.MUTED);
        badge.setPadding(look.px(12), look.px(6), look.px(12), look.px(6));
        badge.setBackground(look.outline(initial ? Look.ACTIVE : Look.FRAME));
        r.addView(badge, wrap());
        r.setOnClickListener(v -> {
            boolean next = !get.get();
            set.accept(next);
            badge.setText(next ? onLabel : offLabel);
            badge.setTextColor(next ? Look.ACTIVE : Look.MUTED);
            badge.setBackground(look.outline(next ? Look.ACTIVE : Look.FRAME));
        });
        return r;
    }

    private LinearLayout shortcutChip(final int bitIndex) {
        final int bit = 1 << bitIndex;
        boolean on = (prefs.getInt(PREF_RAIL_MASK, RAIL_ALL_MASK) & bit) != 0;
        LinearLayout chip = new LinearLayout(this);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(look.px(12), 0, look.px(12), 0);
        chip.setBackground(look.outline(on ? Look.EDGE_LIT : Look.FRAME));
        TextView label = look.text(this, RAIL_SHORTCUT_NAMES[bitIndex], Look.SMALL, on ? Look.WHITE : Look.MUTED, true);
        chip.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView state = look.caps(this, on ? "ON" : "OFF", Look.SMALL, on ? Look.ACTIVE : Look.MUTED);
        chip.addView(state, wrap());
        chip.setOnClickListener(v -> {
            int mask = prefs.getInt(PREF_RAIL_MASK, RAIL_ALL_MASK);
            boolean nextOn = (mask & bit) == 0;
            mask = nextOn ? (mask | bit) : (mask & ~bit);
            prefs.edit().putInt(PREF_RAIL_MASK, mask).apply();
            chip.setBackground(look.outline(nextOn ? Look.EDGE_LIT : Look.FRAME));
            label.setTextColor(nextOn ? Look.WHITE : Look.MUTED);
            state.setText(nextOn ? "ON" : "OFF");
            state.setTextColor(nextOn ? Look.ACTIVE : Look.MUTED);
        });
        return chip;
    }

    private void applyPreset(int renderLines, int fpsCap, String presentMode, String mipBias, int particleCap, int preloadMode, int shadowMode, boolean cloudShadows, int wreckLimit) {
        prefs.edit()
            .putBoolean(PREF_SHADER_CACHE, true)
            .putInt(PREF_SHADOW_MODE, shadowMode)
            .putBoolean(PREF_CLOUD_SHADOWS, cloudShadows)
            .putInt(PREF_WRECK_LIMIT, wreckLimit)
            .putBoolean(PREF_SMOKE_SORT_QUANT, shadowMode < 2)
            .putInt(PREF_RENDER_LINES, renderLines)
            .putInt(PREF_FPS_CAP, fpsCap)
            .putString(PREF_PRESENT_MODE, presentMode)
            .putString(PREF_MIP_BIAS, mipBias)
            .putInt(PREF_PARTICLE_CAP, particleCap)
            .putInt(PREF_PRELOAD_MODE, preloadMode)
            .putBoolean(PREF_GPU_OCEAN, false)
            .putBoolean(PREF_HEALTHBAR_CULL, true)
            .putBoolean(PREF_DYNAMIC_LOD, true)
            .apply();
        showSettings();
    }

    private LinearLayout presetChip(String title, String subtitle, Runnable onPick) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(look.px(10), look.px(6), look.px(10), look.px(6));
        chip.setBackground(look.outline(Look.EDGE));
        chip.addView(look.caps(this, title, Look.SMALL, Look.EDGE_LIT), wrap());
        chip.addView(look.text(this, subtitle, Look.SMALL, Look.SOFT, false), wrap());
        chip.setOnClickListener(v -> onPick.run());
        return chip;
    }

    private String readLastBenchmarkSummary() {
        if (prefs == null || root == null)
            return null;
        String name = prefs.getString(PREF_LAST_BENCH_NAME, null);
        long ts = prefs.getLong(PREF_LAST_BENCH_TS, 0L);
        int frames = prefs.getInt(PREF_LAST_BENCH_FRAMES, 900);
        if (name == null || ts <= 0L)
            return null;
        File gpuStderr = new File(new File(new File(root, USER_DATA), "Logs"), "GpuStderr.txt");
        if (!gpuStderr.isFile() || gpuStderr.lastModified() < ts - 2000L)
            return null;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(gpuStderr.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            int faults = 0;
            int idx = 0;
            while ((idx = text.indexOf("GROUP_ERROR_FATAL", idx)) >= 0) {
                faults++;
                idx += 17;
            }
            String mode = "unknown";
            int presents = -1;
            for (String line : text.split("\n")) {
                int mIdx = line.indexOf("present mode=");
                if (mIdx >= 0) {
                    String rest = line.substring(mIdx + 13).trim();
                    int sp = rest.indexOf(' ');
                    mode = sp > 0 ? rest.substring(0, sp) : rest;
                }
                java.util.regex.Matcher pm = java.util.regex.Pattern.compile("PosixDevice9:\\s*\\d+\\s*draws recorded,\\s*(\\d+)\\s*presents").matcher(line);
                if (pm.find()) {
                    presents = Integer.parseInt(pm.group(1));
                }
            }
            String fpsStr = presents > 0 ? String.format(Locale.US, "~%.1f est. FPS (%d presents)", presents / Math.max(1.0f, frames / 30.0f), presents) : "pending/incomplete";
            return name + " · " + fpsStr + " · Mali faults: " + faults + " · mode: " + mode;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private LinearLayout benchmarkRow(String title, String subtitle, Runnable onRun) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(look.px(14), look.px(8), look.px(14), look.px(8));
        r.setBackground(look.outline(Look.FRAME));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(look.text(this, title, Look.BODY, Look.WHITE, true), wrap());
        TextView sub = look.text(this, subtitle, Look.SMALL, Look.MUTED, false);
        sub.setSingleLine(false);
        words.addView(sub, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 2));
        r.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView badge = look.caps(this, "RUN", Look.SMALL, Look.ACTIVE);
        badge.setPadding(look.px(14), look.px(6), look.px(14), look.px(6));
        badge.setBackground(look.outline(Look.ACTIVE));
        r.addView(badge, wrap());
        r.setOnClickListener(v -> onRun.run());
        return r;
    }

    private void launchBenchmark(String name, int maxFrames) {
        File dir = new File(root, "Scenarios");
        File file = new File(dir, name + ".txt");
        if (!file.isFile()) {
            dir.mkdirs();
            String body;
            if ("android_stress_armor".equals(name)) {
                body = "30 spawn 0 AmericaTankCrusader 20 start0:0:250 45\n"
                    + "30 spawn 0 AmericaVehicleTomahawk 10 start0:-200:250 45\n"
                    + "30 spawn 1 ChinaTankOverlord 20 start1:0:250 55\n"
                    + "30 spawn 1 ChinaVehicleInfernoCannon 10 start1:-200:250 45\n"
                    + "50 attackmove 0 * start1\n50 attackmove 1 * start0\n"
                    + "450 spawn 0 AmericaTankCrusader 15 start0:0:250 45\n"
                    + "450 spawn 0 AmericaVehicleTomahawk 10 start0:-200:250 45\n"
                    + "450 spawn 1 ChinaTankOverlord 15 start1:0:250 55\n"
                    + "450 spawn 1 ChinaVehicleInfernoCannon 10 start1:-200:250 45\n"
                    + "470 attackmove 0 * start1\n470 attackmove 1 * start0\n";
            } else if ("android_stress_crowd".equals(name)) {
                body = "30 spawn 0 AmericaTankCrusader 30 start0:0:300 40\n"
                    + "30 spawn 0 AmericaInfantryRanger 30 start0:250:300 18\n"
                    + "30 spawn 0 AmericaInfantryMissileDefender 20 start0:-250:300 18\n"
                    + "30 spawn 1 ChinaTankBattleMaster 30 start1:0:300 40\n"
                    + "30 spawn 1 ChinaInfantryRedguard 40 start1:250:300 18\n"
                    + "30 spawn 1 ChinaInfantryTankHunter 20 start1:-250:300 18\n"
                    + "60 attackmove 0 * start1\n60 attackmove 1 * start0\n"
                    + "600 spawn 0 AmericaTankCrusader 25 start0:0:300 40\n"
                    + "600 spawn 0 AmericaInfantryRanger 25 start0:250:300 18\n"
                    + "600 spawn 1 ChinaTankBattleMaster 25 start1:0:300 40\n"
                    + "600 spawn 1 ChinaInfantryRedguard 25 start1:250:300 18\n"
                    + "630 attackmove 0 * start1\n630 attackmove 1 * start0\n";
            } else {
                body = "30 spawn 0 AmericaVehicleHumvee 20 start0:0:250 40\n"
                    + "30 spawn 0 AmericaInfantryRanger 25 start0:200:250 18\n"
                    + "30 spawn 1 ChinaTankGattling 20 start1:0:250 40\n"
                    + "30 spawn 1 ChinaInfantryRedguard 25 start1:200:250 18\n"
                    + "50 attackmove 0 * start1\n50 attackmove 1 * start0\n"
                    + "450 spawn 0 AmericaVehicleHumvee 15 start0:0:250 40\n"
                    + "450 spawn 0 AmericaInfantryRanger 20 start0:200:250 18\n"
                    + "450 spawn 1 ChinaTankGattling 15 start1:0:250 40\n"
                    + "450 spawn 1 ChinaInfantryRedguard 20 start1:200:250 18\n"
                    + "470 attackmove 0 * start1\n470 attackmove 1 * start0\n";
            }
            try {
                java.nio.file.Files.write(file.toPath(), body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        }
        prefs.edit()
            .putString(PREF_LAST_BENCH_NAME, name)
            .putInt(PREF_LAST_BENCH_FRAMES, maxFrames)
            .putLong(PREF_LAST_BENCH_TS, System.currentTimeMillis())
            .apply();
        startGame("-quickstart -noshellmap -observer -noFPSLimit -randommap 42 2 small -autoskirmish 2 -takeover -side 0 FactionAmerica -side 1 FactionChina -seed 7 -maxframes " + maxFrames + " -scenario " + name);
    }

    // ---------------------------------------------------------------------------------- servers

    /** Every server the site lists, the picked one lit; a tap on one that answers picks it and goes back home. */
    private void showServers() {
        newPanel(getString(R.string.zh_servers_title), null);
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(rows);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ((LinearLayout.LayoutParams) scroll.getLayoutParams()).topMargin = look.px(12);
        for (final Servers.Server s : servers) {
            boolean usable = s.online && s.ping >= 0;
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(look.px(16), 0, look.px(16), 0);
            row.setBackground(look.outline(s == server ? Look.EDGE_LIT : Look.FRAME));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            row.addView(look.text(this, s.name + (s.region.isEmpty() ? "" : " · " + s.region), Look.BODY,
                usable ? Look.WHITE : Look.MUTED, true), p);
            row.addView(look.text(this, getResources().getQuantityString(R.plurals.zh_players, s.players, s.players), Look.BODY, Look.SOFT, false), wrap());
            TextView ping = look.text(this, !s.online ? getString(R.string.zh_server_down)
                : s.ping >= 0 ? getString(R.string.zh_ping, s.ping) : getString(R.string.zh_no_answer), Look.BODY,
                usable ? Look.ACTIVE : Look.MUTED, false);
            ping.setGravity(Gravity.END);
            ping.setMinWidth(look.px(110));
            row.addView(ping, wrap());
            if (usable)
                row.setOnClickListener(v -> {
                    server = s;
                    home();
                });
            rows.addView(row, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.KEY, rows.getChildCount() == 0 ? 0 : Look.GAP));
        }
        LinearLayout foot = foot();
        addKey(foot, getString(R.string.zh_back), false, false, this::home);
        foot.addView(spacer());
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 12));
    }

    // ---------------------------------------------------------------------------------- mods

    private static final String PREF_ENABLED_MODS = "enabledMods";

    private File modsFolder() {
        return new File(root, "Mods");
    }

    /** Discovers mod subdirectories and .big files inside <root>/Mods/, sorted alphabetically. */
    private List<File> discoverMods() {
        List<File> found = new ArrayList<>();
        File dir = modsFolder();
        File[] entries = dir.isDirectory() ? dir.listFiles() : null;
        if (entries == null)
            return found;
        for (File entry : entries) {
            if (entry.getName().startsWith("."))
                continue;
            if (entry.isDirectory())
                found.add(entry);
            else if (entry.isFile() && entry.getName().toLowerCase(Locale.US).endsWith(".big"))
                found.add(entry);
        }
        Collections.sort(found, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return found;
    }

    /** Enabled mod names in stacking order, pruned to those currently present in <root>/Mods/. */
    private List<String> enabledModNames() {
        List<String> enabled = new ArrayList<>();
        String saved = prefs != null ? prefs.getString(PREF_ENABLED_MODS, "") : "";
        if (saved == null || saved.isEmpty())
            return enabled;
        File dir = modsFolder();
        for (String name : saved.split("\n")) {
            if (name.isEmpty())
                continue;
            File candidate = new File(dir, name);
            if ((candidate.isDirectory() || candidate.isFile()) && !enabled.contains(name))
                enabled.add(name);
        }
        return enabled;
    }

    private void saveEnabledModNames(List<String> names) {
        if (prefs == null)
            return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0)
                sb.append('\n');
            sb.append(names.get(i));
        }
        prefs.edit().putString(PREF_ENABLED_MODS, sb.toString()).apply();
    }

    /** Absolute paths of enabled mods, passed as repeatable -mod arguments to ZeroHourActivity. */
    private ArrayList<String> enabledModPaths() {
        ArrayList<String> paths = new ArrayList<>();
        File dir = modsFolder();
        for (String name : enabledModNames()) {
            File f = new File(dir, name);
            if (f.exists())
                paths.add(f.getAbsolutePath());
        }
        return paths;
    }

    private String modsSummary() {
        List<String> active = enabledModNames();
        if (active.isEmpty()) {
            int available = discoverMods().size();
            if (available > 0)
                return getString(R.string.zh_mods_none_available, available);
            return getString(R.string.zh_mods_empty_hint);
        }
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < active.size(); i++) {
            if (i > 0)
                names.append(", ");
            names.append(active.get(i));
        }
        return getString(R.string.zh_mods_active, active.size(), names.toString());
    }

    private static final long MOD_CATALOG_FRESH_MS = 10 * 60 * 1000L;
    private ModCatalog.Downloads modDownloads;
    private volatile ModCatalog.Catalog modCatalog;
    private volatile String modCatalogStatus = "idle";
    private volatile boolean modCatalogLoading;
    private boolean modsShown;
    private String modsTab = "installed";
    private String modsNotice;
    private final Map<String, TextView> modProgressViews = new HashMap<>();

    private ModCatalog.Downloads modDownloads() {
        if (modDownloads == null) {
            modDownloads = new ModCatalog.Downloads(new ModCatalog.DownloadsListener() {
                @Override
                public void onProgress(final ModCatalog.Progress progress) {
                    runOnUiThread(() -> {
                        if (!modsShown)
                            return;
                        TextView line = modProgressViews.get(progress.id);
                        if (line != null)
                            line.setText(modDownloadText(progress));
                    });
                }

                @Override
                public void onInstalled(String id) {
                    // onStateChanged after the install redraws the lists
                }

                @Override
                public void onError(final String id, final ModCatalog.ModException error) {
                    runOnUiThread(() -> {
                        modsNotice = modErrorText(id, error);
                        if ("mod-moved".equals(error.code) || "bad-catalog".equals(error.code)) {
                            modCatalog = null;
                            modCatalogStatus = "idle";
                        }
                        if (modsShown) {
                            showMods();
                        } else {
                            Toast.makeText(LauncherActivity.this, modsNotice, Toast.LENGTH_LONG).show();
                        }
                    });
                }

                @Override
                public void onStateChanged() {
                    runOnUiThread(() -> {
                        if (modsShown)
                            showMods();
                    });
                }
            });
        }
        return modDownloads;
    }

    private void ensureCatalogLoaded() {
        if (modCatalogLoading)
            return;
        boolean stale = modCatalog != null
            && SystemClock.elapsedRealtime() - modCatalog.loadedAt > MOD_CATALOG_FRESH_MS;
        if (stale || (modCatalog == null && "idle".equals(modCatalogStatus)))
            loadCatalogAsync();
    }

    private void loadCatalogAsync() {
        if (modCatalogLoading)
            return;
        modCatalogLoading = true;
        if (modCatalog == null)
            modCatalogStatus = "loading";
        final Context context = getApplicationContext();
        final File dir = modsFolder();
        final ModCatalog.Downloads downloads = modDownloads();
        new Thread(() -> {
            ModCatalog.Catalog loaded = null;
            String status;
            try {
                if (!downloads.hasAny()) {
                    try {
                        ModCatalog.recoverReplacedMods(dir);
                    } catch (ModCatalog.ModException ignored) {
                    }
                }
                String url = ModCatalog.catalogUrl(context);
                byte[] key = ModCatalog.publicKey(context);
                if (key == null) {
                    status = "no-key";
                } else if (url == null) {
                    status = "unavailable";
                } else {
                    loaded = ModCatalog.loadCatalog(url, key);
                    if (!downloads.hasAny()) {
                        try {
                            ModCatalog.removeStaleDownloads(dir, loaded);
                        } catch (RuntimeException ignored) {
                        }
                    }
                    status = "ready";
                }
            } catch (ModCatalog.ModException e) {
                status = "no-key".equals(e.code) ? "no-key" : "unavailable";
            } catch (Exception e) {
                status = "unavailable";
            }
            final ModCatalog.Catalog catalog = loaded;
            final String resultStatus = status;
            modCatalog = catalog;
            modCatalogStatus = resultStatus;
            modCatalogLoading = false;
            runOnUiThread(() -> {
                if (modsShown && panel != null)
                    showMods();
            });
        }, "zh-mod-catalog").start();
    }

    private void openMods() {
        if (modCatalog == null && !modCatalogLoading)
            modCatalogStatus = "idle";
        modsNotice = null;
        // Prompt for "All files access" if not yet granted, before showing the MODS screen
        SharedPreferences modsPrefs = getSharedPreferences("mods_prefs", MODE_PRIVATE);
        boolean shownFirstLaunch = modsPrefs.getBoolean("files_access_prompt_shown", false);

        if (!ZeroHourActivity.documentsAllowed() && !shownFirstLaunch) {
            // Show a one-time prompt if permission not yet granted
            new android.app.AlertDialog.Builder(this)
                .setTitle("All files access needed")
                .setMessage("Mods and game files are stored in Documents/ZhReforged. " +
                    "Please grant \"All files access\" in system settings to enable mod browsing and ensure your saved games survive uninstallation.")
                .setPositiveButton("Open Settings", (dialog, which) -> {
                    askDocuments();
                    showMods();
                })
                .setNegativeButton("Later", (dialog, which) -> showMods())
                .setOnCancelListener(dialog -> showMods())
                .setCancelable(true)
                .show();
            modsPrefs.edit().putBoolean("files_access_prompt_shown", true).apply();
            return;
        }
        showMods();
    }

    /** Lets the player toggle local mods from <root>/Mods/ and install signed catalog mods. */
    private void showMods() {
        File dir = modsFolder();
        if (!dir.exists())
            dir.mkdirs();
        ensureCatalogLoaded();
        final ModCatalog.Catalog catalog = modCatalog;
        final ModCatalog.Downloads downloads = modDownloads();
        List<File> all = discoverMods();
        List<String> active = enabledModNames();
        List<ModCatalog.InstalledMod> installed = ModCatalog.listInstalled(dir);
        String folderHint = ZeroHourActivity.documentsAllowed()
            ? "Documents/" + ZeroHourActivity.DOCUMENTS_FOLDER + "/Mods"
            : dir.getAbsolutePath();
        newPanel(getString(R.string.zh_mods_title), folderHint);
        modProgressViews.clear();

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        Look.Key installedTab = look.key(this,
            getString(R.string.zh_mods_installed_tab) + " " + all.size(), "installed".equals(modsTab), false);
        installedTab.setOnClickListener(v -> {
            modsTab = "installed";
            showMods();
        });
        LinearLayout.LayoutParams tabParams = new LinearLayout.LayoutParams(0, look.px(Look.KEY), 1);
        tabs.addView(installedTab, tabParams);
        Look.Key libraryTab = look.key(this,
            getString(R.string.zh_mods_library_tab) + (catalog != null ? " " + catalog.mods.size() : ""),
            "library".equals(modsTab), false);
        libraryTab.setOnClickListener(v -> {
            modsTab = "library";
            showMods();
        });
        LinearLayout.LayoutParams libraryParams = new LinearLayout.LayoutParams(0, look.px(Look.KEY), 1);
        libraryParams.leftMargin = look.px(Look.GAP);
        tabs.addView(libraryTab, libraryParams);
        panel.addView(tabs, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 12));

        if (modsNotice != null) {
            TextView notice = look.text(this, modsNotice, Look.SMALL, Look.SOFT, false);
            notice.setSingleLine(false);
            notice.setMaxLines(3);
            notice.setPadding(look.px(12), look.px(8), look.px(12), look.px(8));
            notice.setBackground(look.outline(Look.FRAME));
            panel.addView(notice, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 10));
        }

        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(rows);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ((LinearLayout.LayoutParams) scroll.getLayoutParams()).topMargin = look.px(12);
        if ("library".equals(modsTab))
            renderModLibrary(rows, catalog, installed, downloads);
        else
            renderInstalledMods(rows, all, active, catalog, installed, downloads);

        LinearLayout foot = foot();
        addKey(foot, getString(R.string.zh_back), false, false, this::home);
        foot.addView(spacer());
        if ("installed".equals(modsTab) && !active.isEmpty())
            addKey(foot, getString(R.string.zh_mods_clear), false, false, () -> {
                saveEnabledModNames(Collections.emptyList());
                showMods();
            });
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 12));
        modsShown = true;
    }

    private void renderInstalledMods(LinearLayout rows, List<File> all, List<String> active,
        ModCatalog.Catalog catalog, List<ModCatalog.InstalledMod> installed, ModCatalog.Downloads downloads) {
        if (all.isEmpty()) {
            TextView empty = look.text(this, getString(R.string.zh_mods_empty_body), Look.BODY, Look.MUTED, false);
            empty.setSingleLine(false);
            rows.addView(empty, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
            return;
        }
        Map<String, ModCatalog.InstalledMod> byFolder = new HashMap<>();
        for (ModCatalog.InstalledMod mod : installed)
            byFolder.put(mod.folder, mod);
        for (final File mod : all) {
            final String name = mod.getName();
            final int order = active.indexOf(name);
            final boolean on = order >= 0;
            ModCatalog.InstalledMod info = byFolder.get(name);
            LinearLayout block = new LinearLayout(this);
            block.setOrientation(LinearLayout.VERTICAL);
            block.setPadding(look.px(16), look.px(8), look.px(16), look.px(8));
            block.setBackground(look.outline(on ? Look.EDGE_LIT : Look.FRAME));
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(look.px(Look.KEY));
            String displayName = info != null && info.name != null && !info.name.isEmpty() ? info.name : name;
            row.addView(look.text(this, displayName, Look.BODY, on ? Look.WHITE : Look.SOFT, on),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (info != null && info.verified) {
                TextView verified = look.text(this, "\u2713 " + getString(R.string.zh_mods_verified),
                    Look.SMALL, Look.ACTIVE, false);
                verified.setPadding(look.px(8), 0, look.px(8), 0);
                row.addView(verified, wrap());
            }
            String tag = mod.isDirectory()
                ? (info != null && info.version != null && !info.version.isEmpty() ? modVersion(info.version) : "DIR")
                : Transfer.size(mod.length());
            TextView tagView = look.text(this, tag, Look.SMALL, Look.MUTED, false);
            tagView.setPadding(look.px(8), 0, look.px(8), 0);
            row.addView(tagView, wrap());
            TextView state = look.text(this, on ? ("#" + (order + 1) + " " + getString(R.string.zh_mods_on)) : getString(R.string.zh_mods_off),
                Look.BODY, on ? Look.ACTIVE : Look.MUTED, on);
            state.setGravity(Gravity.END);
            state.setMinWidth(look.px(96));
            row.addView(state, wrap());
            row.setOnClickListener(v -> {
                List<String> updated = enabledModNames();
                if (updated.contains(name))
                    updated.remove(name);
                else
                    updated.add(name);
                saveEnabledModNames(updated);
                showMods();
            });
            block.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(Look.KEY)));

            if (info != null && info.verified) {
                ModCatalog.Progress progress = downloads.progress(info.id);
                boolean busy = downloads.isBusy(info.id);
                if (progress == null && busy) {
                    ModCatalog.ModEntry current = catalog != null ? catalog.find(info.id) : null;
                    progress = new ModCatalog.Progress(info.id, 0, current != null ? current.size : 0, 0);
                }
                if (progress != null) {
                    LinearLayout line = new LinearLayout(this);
                    line.setGravity(Gravity.CENTER_VERTICAL);
                    TextView stateLine = look.text(this, modDownloadText(progress), Look.SMALL, Look.EDGE_LIT, false);
                    stateLine.setSingleLine(false);
                    stateLine.setMaxLines(2);
                    modProgressViews.put(info.id, stateLine);
                    line.addView(stateLine, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                    final ModCatalog.Downloads activeDownloads = downloads;
                    line.addView(modKey(getString(R.string.zh_cancel), false, () -> activeDownloads.cancel(info.id)),
                        modKeyParams(true));
                    block.addView(line, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
                } else {
                    final ModCatalog.ModEntry update = modUpdate(info, catalog);
                    if (update != null) {
                        String fromVersion = info.version != null && !info.version.isEmpty() ? info.version : update.version;
                        TextView note = look.text(this, getString(R.string.zh_mods_update_note, modVersion(fromVersion)),
                            Look.SMALL, Look.MUTED, false);
                        note.setSingleLine(false);
                        note.setMaxLines(3);
                        block.addView(note, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
                        LinearLayout actions = new LinearLayout(this);
                        actions.setGravity(Gravity.END);
                        actions.addView(modKey(getString(R.string.zh_mods_update, modVersion(update.version)), true,
                            () -> installCatalogMod(update, downloads)), modKeyParams(false));
                        block.addView(actions, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
                    }
                }
            }
            rows.addView(block, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, rows.getChildCount() == 0 ? 0 : Look.GAP));
        }
    }

    private void renderModLibrary(LinearLayout rows, ModCatalog.Catalog catalog,
        List<ModCatalog.InstalledMod> installed, ModCatalog.Downloads downloads) {
        String status = catalog != null ? "ready" : modCatalogStatus;
        if (!"ready".equals(status) || catalog.mods.isEmpty()) {
            int message;
            if ("loading".equals(status) || "idle".equals(status))
                message = R.string.zh_mods_catalog_loading;
            else if ("no-key".equals(status))
                message = R.string.zh_mods_catalog_no_key;
            else if ("unavailable".equals(status))
                message = R.string.zh_mods_catalog_offline;
            else
                message = R.string.zh_mods_catalog_empty;
            TextView note = look.text(this, getString(message), Look.BODY, Look.MUTED, false);
            note.setSingleLine(false);
            rows.addView(note, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
            if ("unavailable".equals(status)) {
                LinearLayout actions = new LinearLayout(this);
                actions.addView(modKey(getString(R.string.zh_retry), false, () -> {
                    modsNotice = null;
                    modCatalog = null;
                    modCatalogStatus = "loading";
                    loadCatalogAsync();
                    if (modsShown && panel != null)
                        showMods();
                }), modKeyParams(false));
                rows.addView(actions, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 12));
            }
            return;
        }
        String language = getResources().getConfiguration().getLocales().get(0).getLanguage();
        for (final ModCatalog.ModEntry entry : catalog.mods) {
            ModCatalog.InstalledMod installedMod = ModCatalog.findCatalogInstalled(catalog, installed, entry.id);
            boolean unavailable = entry.unavailable();
            ModCatalog.ModEntry update = installedMod != null && !unavailable
                && (installedMod.version == null || !entry.version.equals(installedMod.version)) ? entry : null;
            ModCatalog.Progress progress = downloads.progress(entry.id);
            boolean busy = downloads.isBusy(entry.id);
            if (progress == null && busy)
                progress = new ModCatalog.Progress(entry.id, 0, entry.size, 0);

            LinearLayout block = new LinearLayout(this);
            block.setOrientation(LinearLayout.VERTICAL);
            block.setPadding(look.px(16), look.px(12), look.px(16), look.px(12));
            block.setBackground(look.outline(Look.FRAME));
            LinearLayout top = new LinearLayout(this);
            LinearLayout words = new LinearLayout(this);
            words.setOrientation(LinearLayout.VERTICAL);
            words.addView(look.text(this, entry.name, Look.BODY, Look.WHITE, true), wrap());
            String detail = joinModParts(modVersion(entry.version), entry.author);
            if (!detail.isEmpty()) {
                TextView detailView = look.text(this, detail, Look.SMALL, Look.MUTED, false);
                words.addView(detailView, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));
            }
            if (entry.description != null && !entry.description.trim().isEmpty()) {
                TextView description = look.text(this, entry.description, Look.SMALL, Look.SOFT, false);
                description.setSingleLine(false);
                description.setMaxLines(5);
                words.addView(description, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
            }
            if (update != null) {
                String fromVersion = installedMod.version != null && !installedMod.version.isEmpty()
                    ? installedMod.version : entry.version;
                TextView note = look.text(this, getString(R.string.zh_mods_update_note, modVersion(fromVersion)),
                    Look.SMALL, Look.MUTED, false);
                note.setSingleLine(false);
                note.setMaxLines(3);
                words.addView(note, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
            }
            if (entry.requires != null) {
                TextView requires = look.text(this,
                    getString(R.string.zh_mods_needs, modRequirementName(catalog, entry.requires)),
                    Look.SMALL, Look.MUTED, false);
                requires.setSingleLine(false);
                words.addView(requires, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
            }
            if (unavailable) {
                String reason = "tr".equals(language) && entry.unavailableTr != null && !entry.unavailableTr.trim().isEmpty()
                    ? entry.unavailableTr : entry.unavailableEn;
                TextView reasonView = look.text(this, reason, Look.SMALL, Look.MUTED, false);
                reasonView.setSingleLine(false);
                words.addView(reasonView, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 6));
            }
            LinearLayout.LayoutParams wordsParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            top.addView(words, wordsParams);

            LinearLayout side = new LinearLayout(this);
            side.setOrientation(LinearLayout.VERTICAL);
            TextView size = look.text(this, Transfer.size(entry.size), Look.SMALL, Look.SOFT, false);
            size.setGravity(Gravity.END);
            side.addView(size, wrap());
            String standingText;
            int standingColour;
            if (unavailable) {
                standingText = getString(R.string.zh_mods_unavailable);
                standingColour = Look.MUTED;
            } else if (progress != null) {
                standingText = modDownloadText(progress);
                standingColour = Look.EDGE_LIT;
            } else if (installedMod != null) {
                standingText = getString(update != null ? R.string.zh_mods_update_available : R.string.zh_mods_installed);
                standingColour = Look.ACTIVE;
            } else {
                standingText = getString(R.string.zh_mods_not_installed);
                standingColour = Look.MUTED;
            }
            TextView standing = look.text(this, standingText, Look.SMALL, standingColour, false);
            standing.setGravity(Gravity.END);
            standing.setSingleLine(false);
            standing.setMaxWidth(look.px(190));
            if (progress != null)
                modProgressViews.put(entry.id, standing);
            side.addView(standing, row(ViewGroup.LayoutParams.WRAP_CONTENT, -1, 4));
            LinearLayout.LayoutParams sideParams = wrap();
            sideParams.leftMargin = look.px(12);
            top.addView(side, sideParams);
            block.addView(top);

            LinearLayout actions = new LinearLayout(this);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            if (unavailable) {
                if (entry.homepage != null && !entry.homepage.trim().isEmpty())
                    actions.addView(modKey(getString(R.string.zh_mods_open_page), false, () -> openModPage(entry)),
                        modKeyParams(false));
            } else if (progress != null) {
                final ModCatalog.Downloads activeDownloads = downloads;
                actions.addView(modKey(getString(R.string.zh_cancel), false, () -> activeDownloads.cancel(entry.id)),
                    modKeyParams(false));
            } else if (installedMod != null) {
                if (update != null)
                    actions.addView(modKey(getString(R.string.zh_mods_update, modVersion(entry.version)), true,
                        () -> installCatalogMod(entry, downloads)), modKeyParams(false));
                actions.addView(modKey(getString(R.string.zh_mods_remove), false,
                    () -> removeCatalogMod(entry, downloads)), modKeyParams(actions.getChildCount() > 0));
            } else {
                actions.addView(modKey(getString(R.string.zh_mods_install), true,
                    () -> installCatalogMod(entry, downloads)), modKeyParams(false));
            }
            if (actions.getChildCount() > 0)
                block.addView(actions, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
            rows.addView(block, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, rows.getChildCount() == 0 ? 0 : Look.GAP));
        }
    }

    private Look.Key modKey(String label, boolean primary, Runnable action) {
        Look.Key key = look.key(this, label, primary, false);
        key.setOnClickListener(v -> action.run());
        return key;
    }

    private LinearLayout.LayoutParams modKeyParams(boolean marginLeft) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(Look.KEY));
        if (marginLeft)
            p.leftMargin = look.px(Look.GAP);
        return p;
    }

    private static String modVersion(String version) {
        if (version == null || version.isEmpty())
            return null;
        return Character.isDigit(version.charAt(0)) ? "v" + version : version;
    }

    private static String joinModParts(String first, String second) {
        StringBuilder out = new StringBuilder();
        if (first != null && !first.isEmpty())
            out.append(first);
        if (second != null && !second.trim().isEmpty()) {
            if (out.length() > 0)
                out.append(" \u00b7 ");
            out.append(second.trim());
        }
        return out.toString();
    }

    private String modDownloadText(ModCatalog.Progress progress) {
        int percent = progress.total > 0 ? (int) Math.floor(progress.received * 100.0 / progress.total) : 0;
        double speed = progress.speed / (1024.0 * 1024.0);
        double left = Math.max(0, progress.total - progress.received) / (1024.0 * 1024.0);
        return getString(R.string.zh_mods_downloading, percent,
            String.format(Locale.US, "%.1f", speed), String.format(Locale.US, "%.1f", left));
    }

    private String modRequirementName(ModCatalog.Catalog catalog, String requires) {
        String[] parts = requires.split("@", -1);
        String id = parts[0];
        String name = id;
        if (catalog != null) {
            ModCatalog.ModEntry base = catalog.find(id);
            if (base != null)
                name = base.name;
        }
        String version = parts.length > 1 ? modVersion(parts[1]) : null;
        return joinModParts(name, version);
    }

    private ModCatalog.ModEntry modUpdate(ModCatalog.InstalledMod mod, ModCatalog.Catalog catalog) {
        if (catalog == null || mod == null || !mod.verified)
            return null;
        ModCatalog.ModEntry entry = catalog.find(mod.id);
        if (entry == null || entry.unavailable())
            return null;
        if (mod.version != null && entry.version.equals(mod.version))
            return null;
        return entry;
    }

    private void installCatalogMod(final ModCatalog.ModEntry entry, final ModCatalog.Downloads downloads) {
        modsNotice = null;
        ModCatalog.Catalog catalog = modCatalog;
        if (catalog == null) {
            modCatalogStatus = "idle";
            if (modsShown)
                showMods();
            return;
        }
        downloads.installWithRequirements(entry, catalog, modsFolder());
    }

    private void removeCatalogMod(final ModCatalog.ModEntry entry, final ModCatalog.Downloads downloads) {
        modsNotice = null;
        final File dir = modsFolder();
        new Thread(() -> {
            ModCatalog.ModException failure = null;
            try {
                ModCatalog.removeMod(dir, entry.id);
            } catch (ModCatalog.ModException e) {
                failure = e;
            }
            final ModCatalog.ModException error = failure;
            runOnUiThread(() -> {
                if (error != null) {
                    modsNotice = modErrorText(entry.id, error);
                } else {
                    saveEnabledModNames(enabledModNames());
                }
                if (modsShown)
                    showMods();
            });
        }, "zh-mod-remove-" + entry.id).start();
    }

    private void openModPage(ModCatalog.ModEntry entry) {
        String url = ModCatalog.secureUrl(entry.homepage);
        if (url == null) {
            modsNotice = getString(R.string.zh_mods_err_open_page);
            if (modsShown)
                showMods();
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            modsNotice = getString(R.string.zh_mods_err_open_page);
            if (modsShown)
                showMods();
        }
    }

    private String modErrorText(String id, ModCatalog.ModException error) {
        String arg = error.detail != null && !error.detail.isEmpty() ? error.detail : id;
        switch (error.code) {
            case "game-running":
                return getString(R.string.zh_mods_err_game_running);
            case "mod-in-use":
                return getString(R.string.zh_mods_err_mod_in_use, arg);
            case "mod-unavailable":
                return getString(R.string.zh_mods_err_mod_unavailable, arg);
            case "mod-local-exists":
                return getString(R.string.zh_mods_err_mod_local_exists, arg);
            case "mod-not-in-catalog":
                return getString(R.string.zh_mods_err_mod_not_in_catalog, arg);
            case "mod-not-catalog":
                return getString(R.string.zh_mods_err_mod_not_catalog, arg);
            case "mod-locked":
                return getString(R.string.zh_mods_err_mod_locked, arg);
            case "mod-moved":
                return getString(R.string.zh_mods_err_mod_moved, arg);
            case "no-space":
                return getString(R.string.zh_mods_err_no_space, arg);
            case "download-failed":
                return getString(R.string.zh_mods_err_download, arg);
            case "download-mismatch":
                return getString(R.string.zh_mods_err_download_mismatch, arg);
            case "write-failed":
                return getString(R.string.zh_mods_err_write, arg);
            case "bad-catalog":
            case "bad-signature":
            case "http":
            case "network":
                return getString(R.string.zh_mods_catalog_offline);
            default:
                return getString(R.string.zh_mods_err_install, arg);
        }
    }

    // ---------------------------------------------------------------------------------- layout

    /**
     * One panel at the right over the footage, as the desktop launcher's menu stands (the owner's 2026-12-05 call:
     * the launcher's screens need not fill the screen, the game's touch sheets still do): PANEL_SHARE of the width,
     * never under PANEL_MIN u nor wider than the safe area, the cutout and 36 u at the right, PANEL_MARGIN u off the
     * top and the foot. Home only stands as tall as its boxes (panelFits; the owner, same day). Its Frost follows
     * the box the panel takes once it is laid out (followPanel).
     */
    private void placePanel() {
        if (panel == null)
            return;
        int safe = screenWidth - sideInset(insetLeft) - sideInset(insetRight);
        int width = Math.min(safe, Math.max(look.px(PANEL_MIN), Math.round(screenWidth * PANEL_SHARE)));
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) panel.getLayoutParams();
        p.width = width;
        p.height = panelFits ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT;
        p.gravity = Gravity.END | Gravity.TOP;
        p.rightMargin = sideInset(insetRight);
        p.topMargin = Math.max(insetTop, look.px(PANEL_MARGIN));
        p.bottomMargin = Math.max(insetBottom, look.px(PANEL_MARGIN));
        panel.setLayoutParams(p);
    }

    /** The Frost takes the panel's laid-out box, so a panel as tall as its content is blurred no further. */
    private void followPanel(View laidOut) {
        if (frost == null || laidOut != panel)
            return;
        FrameLayout.LayoutParams f = (FrameLayout.LayoutParams) frost.getLayoutParams();
        if (f.width == laidOut.getWidth() && f.height == laidOut.getHeight() && f.leftMargin == laidOut.getLeft() && f.topMargin == laidOut.getTop())
            return;
        f.width = laidOut.getWidth();
        f.height = laidOut.getHeight();
        f.gravity = Gravity.START | Gravity.TOP;
        f.leftMargin = laidOut.getLeft();
        f.topMargin = laidOut.getTop();
        frost.setLayoutParams(f);
    }

    private boolean panelFits;

    private int sideInset(int cutout) {
        return Math.max(cutout, look.px(Look.INSET));
    }

    /** The panel's inner width in px: its box less the body's 24 u at each side. */
    private int bodyWidth() {
        int safe = screenWidth - sideInset(insetLeft) - sideInset(insetRight);
        int width = Math.min(safe, Math.max(look.px(PANEL_MIN), Math.round(screenWidth * PANEL_SHARE)));
        return width - 2 * look.px(PAD_SIDE);
    }

    // The sheet's measures: the body 24 u in from the sides, the key row 16 u off the foot.
    private static final float PAD_SIDE = 24, PAD_TOP = 20, PAD_FOOT = 16;
    private static final float PANEL_SHARE = 0.56f, PANEL_MIN = 440, PANEL_MARGIN = 24, FROST_BLUR = 6;
    private static final int PANEL_GLASS = 0x80000000;
    private Battle.Frost frost;

    /** A new panel with the title and its line; returns it for the body to go under. */
    private LinearLayout newPanel(String title, String subtitle) {
        if (scanner != null) {
            scanner.stop();
            scanner = null;
        }
        for (int i = screen.getChildCount() - 1; i >= 0; i--)
            if (screen.getChildAt(i) != battle && screen.getChildAt(i) != frost)
                screen.removeViewAt(i);
        if (battle == null) {
            battle = new Battle(this);
            screen.addView(battle, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            frost = battle.frost(FROST_BLUR * look.u);
            screen.addView(frost, 1, new FrameLayout.LayoutParams(0, 0));
        }
        homeShown = false;
        scanShown = false;
        modsShown = false;
        settingsShown = false;
        modProgressViews.clear();
        panelFits = false;
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> followPanel(v));
        panel.setBackground(look.panel(PANEL_GLASS));
        panel.setPadding(look.px(PAD_SIDE), look.px(PAD_TOP), look.px(PAD_SIDE), look.px(PAD_FOOT));
        screen.addView(panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        placePanel();
        panel.addView(look.caps(this, title, Look.TITLE, Look.WHITE), wrap());
        if (subtitle != null)
            panel.addView(look.text(this, subtitle, Look.BODY, Look.MUTED, false), row(ViewGroup.LayoutParams.WRAP_CONTENT, -1, 6));
        panel.addView(look.rule(this), row(ViewGroup.LayoutParams.MATCH_PARENT, 1, 10));
        return panel;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** width in px or a LayoutParams constant; height in u (-1 for wrap); top margin in u. */
    private LinearLayout.LayoutParams row(int width, float height, float top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(width, height < 0 ? ViewGroup.LayoutParams.WRAP_CONTENT : look.px(height));
        p.topMargin = look.px(top);
        return p;
    }

    private View spacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(0, 0, 1));
        return v;
    }

    /** The foot: a word or a secondary key on the left, the main key on the right. */
    private LinearLayout foot() {
        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        return foot;
    }

    private Look.Key addKey(LinearLayout foot, String label, boolean primary, boolean chevron, final Runnable action) {
        Look.Key key = look.key(this, label, primary, chevron);
        key.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(Look.PRIMARY_KEY));
        if (foot.getChildCount() > 0)
            p.leftMargin = look.px(Look.GAP * 2);
        foot.addView(key, p);
        return key;
    }

    /** A question or a state: title, one line, the secondary key bottom left and the main key bottom right. */
    private void message(String title, String body, String no, Runnable onNo, String yes, Runnable onYes) {
        newPanel(title, null);
        if (body != null) {
            TextView t = look.text(this, body, Look.BODY, Look.SOFT, false);
            t.setSingleLine(false);
            t.setMaxLines(3);
            panel.addView(t, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 24));
        }
        panel.addView(spacer());
        LinearLayout foot = foot();
        if (no != null)
            addKey(foot, no, false, false, onNo);
        foot.addView(spacer());
        if (yes != null)
            addKey(foot, yes, true, false, onYes);
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 0));
    }

    // ---------------------------------------------------------------------------------- scan screen

    private void showScan() {
        newPanel(getString(R.string.zh_files_title), getString(R.string.zh_files_sub));
        scanShown = true;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ((LinearLayout.LayoutParams) body.getLayoutParams()).topMargin = look.px(12);

        // the viewfinder: the SCAN key until the player taps it, then the camera
        FrameLayout finder = new FrameLayout(this);
        finder.setBackgroundColor(0xFF22242A);
        finder.setForeground(look.outline(Look.FRAME));
        // 300 u on a phone; on a 16:10 or 4:3 tablet no more than 40% of the body, so the steps keep their words.
        body.addView(finder, new LinearLayout.LayoutParams(Math.min(look.px(300), bodyWidth() * 2 / 5), ViewGroup.LayoutParams.MATCH_PARENT));
        preview = new TextureView(this);
        preview.setVisibility(View.GONE);
        finder.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        finder.addView(look.corners(this), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scanKey = look.key(this, getString(R.string.zh_scan), true, false);
        scanKey.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scan();
            }
        });
        finder.addView(scanKey, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(Look.PRIMARY_KEY), Gravity.CENTER));
        scanStatus = look.text(this, "", Look.SMALL, Look.WHITE, false);
        scanStatus.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM);
        sp.bottomMargin = look.px(10);
        finder.addView(scanStatus, sp);

        // the steps, the Wi-Fi line, the typed address
        LinearLayout steps = new LinearLayout(this);
        steps.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams stepsParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        stepsParams.leftMargin = look.px(34);
        body.addView(steps, stepsParams);
        int[] words = { R.string.zh_step_1, R.string.zh_step_2, R.string.zh_step_3 };
        // The PC launcher's three steps seen from the phone, step 3 lit: the one done here.
        for (int i = 0; i < 3; i++) {
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.addView(look.step(this, i + 1, i == 2), new LinearLayout.LayoutParams(look.px(52), look.px(52)));
            TextView t = look.text(this, getString(words[i]), 20, i == 2 ? Look.WHITE : Look.SOFT, i == 2);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            tp.leftMargin = look.px(16);
            line.addView(t, tp);
            steps.addView(line, row(ViewGroup.LayoutParams.MATCH_PARENT, 52, i == 0 ? 0 : 14));
        }
        steps.addView(look.text(this, getString(R.string.zh_same_wifi), Look.BODY, Look.MUTED, false),
            row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 18));

        addressRow = new LinearLayout(this);
        addressRow.setGravity(Gravity.CENTER_VERTICAL);
        addressRow.setVisibility(View.GONE);
        address = new EditText(this);
        address.setSingleLine(true);
        address.setHint(R.string.zh_address_hint);
        address.setHintTextColor(Look.MUTED);
        address.setTextColor(Look.WHITE);
        address.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Look.BODY * look.u);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        address.setBackground(look.outline(Look.EDGE));
        address.setPadding(look.px(12), 0, look.px(12), 0);
        address.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                connect(address.getText().toString());
                return true;
            }
        });
        addressRow.addView(address, new LinearLayout.LayoutParams(0, look.px(Look.KEY), 1));
        addKey(addressRow, getString(R.string.zh_connect), false, false, new Runnable() {
            @Override
            public void run() {
                connect(address.getText().toString());
            }
        }).getLayoutParams().height = look.px(Look.KEY);
        steps.addView(addressRow, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 16));
        steps.addView(spacer());
        folderNote = look.text(this, "", Look.BODY, Look.ACTIVE, false);
        steps.addView(folderNote, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 0));

        // The key row runs the panel's whole width under the body, as on every other screen: secondary
        // bottom left, the folder import bottom right, never squeezed by the viewfinder.
        LinearLayout foot = foot();
        addKey(foot, getString(R.string.zh_address), false, false, new Runnable() {
            @Override
            public void run() {
                addressRow.setVisibility(View.VISIBLE);
                address.requestFocus();
                ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .showSoftInput(address, 0);
            }
        });
        if (!ZeroHourActivity.documentsAllowed()) {
            Look.Key grant = addKey(foot, getString(R.string.zh_grant_file_access), true, false, this::askDocuments);
            ((LinearLayout.LayoutParams) grant.getLayoutParams()).leftMargin = look.px(Look.GAP);
        }
        foot.addView(spacer());
        addKey(foot, getString(R.string.zh_folder), false, true, new Runnable() {
            @Override
            public void run() {
                pickFolder();
            }
        });
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 12));
    }

    private void scan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.CAMERA }, CAMERA);
            return;
        }
        scanKey.setVisibility(View.GONE);
        preview.setVisibility(View.VISIBLE);
        scanStatus.setText(R.string.zh_scanning);
        scanner = new QrScanner(this, preview, this);
        scanner.start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == NOTIFICATIONS) {
            startGame(launchArgs);
            return;
        }
        if (requestCode != CAMERA || scanKey == null)
            return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED)
            scan();
        else
            onCameraFailed();
    }

    @Override
    public void onCameraFailed() {
        if (scanStatus == null)
            return;
        if (scanner != null) {
            scanner.stop();
            scanner = null;
        }
        preview.setVisibility(View.GONE);
        scanKey.setVisibility(View.VISIBLE);
        scanStatus.setText(R.string.zh_no_camera);
        addressRow.setVisibility(View.VISIBLE);
    }

    @Override
    public void onCode(String text) {
        connect(text);
    }

    private void connect(String code) {
        Transfer t = Transfer.fromCode(code, root, prefs, this);
        if (t == null) {
            if (scanner != null) {
                scanner.stop();
                scanner = null;
                preview.setVisibility(View.GONE);
                scanKey.setVisibility(View.VISIBLE);
            }
            scanStatus.setText(R.string.zh_err_code);
            return;
        }
        if (scanner != null) {
            scanner.stop();
            scanner = null;
        }
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
            .hideSoftInputFromWindow(screen.getWindowToken(), 0);
        start(t);
    }

    @SuppressWarnings("deprecation")
    private void pickFolder() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_FOLDER && resultCode == RESULT_OK && data != null && data.getData() != null)
            start(Transfer.fromFolder(data.getData(), getContentResolver(), root, prefs, this));
    }

    // ---------------------------------------------------------------------------------- progress screen

    private void start(Transfer t) {
        transfer = t;
        failed = false;
        showProgress(t);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(t, "zh-transfer").start();
    }

    /**
     * The PC launcher's send screen seen from the phone: the hero square where the viewfinder was, and beside it
     * one line of state, the big percentage with the speed, the bar, and a meter for each game and the check.
     */
    private void showProgress(Transfer t) {
        newPanel(getString(R.string.zh_files_title), null);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ((LinearLayout.LayoutParams) body.getLayoutParams()).topMargin = look.px(12);
        hero = look.new Hero(this);
        body.addView(hero, new LinearLayout.LayoutParams(Math.min(look.px(300), bodyWidth() * 2 / 5), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sideParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        sideParams.leftMargin = look.px(34);
        body.addView(side, sideParams);

        status = look.text(this, getString(t.fromPc ? R.string.zh_receiving : R.string.zh_copying_folder), 20, Look.SOFT, false);
        side.addView(status, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 0));
        LinearLayout figure = new LinearLayout(this);
        figure.setGravity(Gravity.BOTTOM);
        percent = look.text(this, "0%", 56, Look.WHITE, true);
        figure.addView(percent, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        speed = look.text(this, "", 20, Look.SOFT, false);
        speed.setPadding(0, 0, 0, look.px(8));
        figure.addView(speed, wrap());
        side.addView(figure, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));
        overall = look.new Meter(this, Look.EDGE_LIT);
        side.addView(overall, row(ViewGroup.LayoutParams.MATCH_PARENT, 16, 8));
        LinearLayout under = new LinearLayout(this);
        total = look.text(this, "", Look.BODY, Look.SOFT, false);
        under.addView(total, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        now = look.text(this, "", Look.BODY, Look.MUTED, false);
        under.addView(now, wrap());
        side.addView(under, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));

        zeroHourState = gameRow(side, getString(R.string.zh_zero_hour), 16);
        zeroHourBar = lastBar;
        generalsState = gameRow(side, getString(R.string.zh_generals), 6);
        generalsBar = lastBar;
        // Both sources hash every file against known-files.json's list.
        shaState = gameRow(side, getString(R.string.zh_sha), 6);
        shaBar = lastBar;
        paint(t);

        LinearLayout foot = foot();
        hint = look.text(this, t.fromPc ? getString(R.string.zh_keep_on) : "", Look.BODY, Look.MUTED, false);
        foot.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        cancelKey = addKey(foot, getString(R.string.zh_cancel), false, false, new Runnable() {
            @Override
            public void run() {
                if (failed)
                    showScan();
                else
                    transfer.cancelled = true;
            }
        });
        playKey = addKey(foot, getString(R.string.zh_play), false, false, new Runnable() {
            @Override
            public void run() {
                playOrRetry();
            }
        });
        playKey.setEnabled(false);
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 12));
    }

    private Look.Meter lastBar;

    /** NAME · its bar · how much of it is in. Fixed side columns, so the three bars start and end together. */
    private TextView gameRow(LinearLayout into, String name, float top) {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(look.caps(this, name, Look.SMALL, Look.ACTIVE), new LinearLayout.LayoutParams(look.px(100), ViewGroup.LayoutParams.WRAP_CONTENT));
        lastBar = look.new Meter(this, Look.EDGE);
        line.addView(lastBar, new LinearLayout.LayoutParams(0, look.px(12), 1));
        TextView state = look.text(this, "", Look.SMALL, Look.MUTED, false);
        state.setGravity(Gravity.END);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(look.px(140), ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.leftMargin = look.px(Look.GAP);
        line.addView(state, sp);
        into.addView(line, row(ViewGroup.LayoutParams.MATCH_PARENT, 26, top));
        return state;
    }

    @Override
    public void onProgress(final Transfer t) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (t == transfer && total != null)
                    paint(t);
            }
        });
    }

    private void paint(Transfer t) {
        long all = Math.max(1, t.totalBytes);
        float fraction = t.doneBytes / (float) all;
        percent.setText(String.format(java.util.Locale.getDefault(), "%d%%", (int) (100 * t.doneBytes / all)));
        overall.set(fraction);
        hero.set(fraction, false, failed);
        if (t.totalBytes > 0)
            total.setText(getString(R.string.zh_total, Transfer.size(t.doneBytes), Transfer.size(t.totalBytes)));
        now.setText(t.doneBytes < t.totalBytes ? t.current : "");
        paintSpeed(t.bytesPerSecond, t.totalBytes - t.doneBytes);
        paintGame(zeroHourState, zeroHourBar, t.zeroHourBytes, t.zeroHourDone);
        paintGame(generalsState, generalsBar, t.generalsBytes, t.generalsDone);
        // A tick only once every file matched known-files.json; an edition not on it shows the count alone.
        boolean allChecked = t.fileCount > 0 && t.checked == t.fileCount;
        shaBar.set(t.fileCount > 0 ? t.checked / (float) t.fileCount : 0);
        shaState.setText((allChecked ? "✓ " : "") + getString(R.string.zh_count, t.checked, t.fileCount));
        shaState.setTextColor(allChecked ? Look.ACTIVE : Look.MUTED);
    }

    private void paintSpeed(double bytesPerSecond, long bytesLeft) {
        if (bytesPerSecond <= 0)
            return;
        long left = (long) (bytesLeft / bytesPerSecond);
        String time = left >= 120 ? getString(R.string.zh_minutes, (int) (left / 60)) : getString(R.string.zh_seconds, (int) left);
        speed.setText(getString(R.string.zh_speed, String.format(java.util.Locale.getDefault(), "%.1f", bytesPerSecond / 1e6), time));
    }

    private void paintGame(TextView state, Look.Meter bar, long bytes, long done) {
        bar.set(bytes > 0 ? done / (float) bytes : 0);
        boolean in = bytes > 0 && done >= bytes;
        state.setText(in ? "✓ " + Transfer.size(bytes) : bytes > 0 ? getString(R.string.zh_total, Transfer.size(done), Transfer.size(bytes)) : "");
        state.setTextColor(in ? Look.ACTIVE : Look.MUTED);
    }

    @Override
    public void onFinished(final Transfer t, final int error, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (t != transfer || playKey == null)
                    return;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                paint(t);
                if (error == -1) {
                    showScan();
                    return;
                }
                if (error != 0) {
                    failed = true;
                    hero.set(t.doneBytes / (float) Math.max(1, t.totalBytes), false, true);
                    status.setText(detail != null ? getString(error, detail) : getString(error));
                    status.setTextColor(Look.WHITE);
                    hint.setText("");
                    cancelKey.setLabel(getString(R.string.zh_back));
                    playKey.setLabel(getString(R.string.zh_retry));
                    playKey.setPrimary(true);
                    playKey.setEnabled(true);
                    return;
                }
                if (!Transfer.complete(root, prefs)) {
                    // A folder brought one game; the other is still to come.
                    showScan();
                    folderNote.setText(R.string.zh_pick_generals);
                    return;
                }
                // Every file in: the PC's green check, here in the menu's lime.
                hero.set(1, true, false);
                status.setText(R.string.zh_all_in);
                status.setTextColor(Look.ACTIVE);
                overall.setFill(Look.ACTIVE);
                speed.setText("");
                now.setText("");
                hint.setText("");
                cancelKey.setVisibility(View.GONE);
                playKey.setPrimary(true);
                playKey.setEnabled(true);
            }
        });
    }

    private void playOrRetry() {
        if (failed)
            start(transfer.again()); // the same source; what is already here is kept or resumed
        else
            files(); // on to the game data
    }

    // ---------------------------------------------------------------------------------- game data

    private GameData data;
    private TextView filesState;
    private Look.Meter filesBar;

    /**
     * 4. The fork's own data in step with this APK's version on the channel (GameData). No list, or no entry for
     * this version, plays with the data that is here; with none here it asks for the connection once.
     */
    private void syncData() {
        final Map<String, String> paths = GameData.paths(this);
        if (paths == null) {
            home(); // a build without the list: the data is pushed by hand
            return;
        }
        final GameData d = GameData.forVersion(this, root, list, installedVersion, this);
        if (d == null) {
            dataOffline();
            return;
        }
        data = d;
        showSplash(getString(R.string.zh_data_checking), null);
        new Thread(() -> {
            int count;
            try {
                count = d.plan(paths);
            } catch (Exception e) {
                count = -1;
            }
            final int n = count;
            runOnUiThread(() -> {
                if (d != data)
                    return;
                if (n == 0)
                    home();
                else if (n < 0)
                    dataOffline();
                else
                    startData(d);
            });
        }, "zh-data-plan").start();
    }

    private void dataOffline() {
        if (GameData.present(root)) {
            home();
            return;
        }
        message(getString(R.string.zh_data_title), getString(R.string.zh_data_needs_net), getString(R.string.zh_play_anyway), this::home,
            getString(R.string.zh_retry), () -> {
                message(getString(R.string.zh_data_title), getString(R.string.zh_checking), null, null, null, null);
                new Thread(() -> {
                    list = Channel.read(LauncherActivity.this);
                    runOnUiThread(this::syncData);
                }, "zh-data-list").start();
            });
    }

    private void startData(GameData d) {
        data = d;
        failed = false;
        showData(d);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(d, "zh-data").start();
    }

    /** The transfer screen's layout: the hero square, the state, the percentage and speed, the bar, the files count. */
    private void showData(final GameData d) {
        newPanel(getString(R.string.zh_data_title), null);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ((LinearLayout.LayoutParams) body.getLayoutParams()).topMargin = look.px(12);
        hero = look.new Hero(this);
        body.addView(hero, new LinearLayout.LayoutParams(Math.min(look.px(300), bodyWidth() * 2 / 5), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sideParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        sideParams.leftMargin = look.px(34);
        body.addView(side, sideParams);

        status = look.text(this, getString(R.string.zh_data_fetching, d.version), 20, Look.SOFT, false);
        side.addView(status, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 0));
        LinearLayout figure = new LinearLayout(this);
        figure.setGravity(Gravity.BOTTOM);
        percent = look.text(this, "0%", 56, Look.WHITE, true);
        // The percentage keeps its width ("100%" was cut to "10..." beside a long speed); the speed gives way.
        figure.addView(percent, wrap());
        speed = look.text(this, "", 20, Look.SOFT, false);
        speed.setPadding(look.px(16), 0, 0, look.px(8));
        speed.setGravity(Gravity.END);
        figure.addView(speed, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        side.addView(figure, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 4));
        overall = look.new Meter(this, Look.EDGE_LIT);
        side.addView(overall, row(ViewGroup.LayoutParams.MATCH_PARENT, 16, 8));
        LinearLayout under = new LinearLayout(this);
        total = look.text(this, "", Look.BODY, Look.SOFT, false);
        under.addView(total, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        now = look.text(this, "", Look.BODY, Look.MUTED, false);
        now.setSingleLine(true);
        now.setEllipsize(android.text.TextUtils.TruncateAt.START);
        under.addView(now, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        side.addView(under, row(ViewGroup.LayoutParams.MATCH_PARENT, -1, 8));
        filesState = gameRow(side, getString(R.string.zh_data_files), 16);
        filesBar = lastBar;
        paintData(d);

        LinearLayout foot = foot();
        hint = look.text(this, "", Look.BODY, Look.MUTED, false);
        foot.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // Cancel keeps every file already in and plays with what is here; after a failure it reads PLAY ANYWAY.
        cancelKey = addKey(foot, getString(R.string.zh_cancel), false, false, () -> {
            if (failed)
                home();
            else
                d.cancelled = true;
        });
        playKey = addKey(foot, getString(R.string.zh_play), false, false, () -> {
            if (!failed) {
                home();
                return;
            }
            try {
                startData(data.again(this, root));
            } catch (org.json.JSONException e) {
                home();
            }
        });
        playKey.setEnabled(false);
        panel.addView(foot, row(ViewGroup.LayoutParams.MATCH_PARENT, Look.PRIMARY_KEY, 12));
    }

    private void paintData(GameData d) {
        long all = Math.max(1, d.totalBytes);
        float fraction = d.doneBytes / (float) all;
        percent.setText(String.format(java.util.Locale.getDefault(), "%d%%", (int) (100 * d.doneBytes / all)));
        overall.set(fraction);
        hero.set(fraction, false, failed);
        total.setText(getString(R.string.zh_total, Transfer.size(d.doneBytes), Transfer.size(d.totalBytes)));
        now.setText(d.doneBytes < d.totalBytes ? d.current : "");
        paintSpeed(d.bytesPerSecond, d.totalBytes - d.doneBytes);
        filesBar.set(d.fileCount > 0 ? d.filesDone / (float) d.fileCount : 0);
        filesState.setText(getString(R.string.zh_count, d.filesDone, d.fileCount));
    }

    @Override
    public void onProgress(final GameData d) {
        runOnUiThread(() -> {
            if (d == data && filesState != null)
                paintData(d);
        });
    }

    @Override
    public void onFinished(final GameData d, final String failedFile) {
        runOnUiThread(() -> {
            if (d != data || playKey == null)
                return;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (d.cancelled) {
                home();
                return;
            }
            paintData(d);
            if (failedFile != null) {
                failed = true;
                hero.set(d.doneBytes / (float) Math.max(1, d.totalBytes), false, true);
                status.setText(getString(R.string.zh_data_failed, new File(failedFile).getName()));
                status.setTextColor(Look.WHITE);
                status.setSingleLine(false);
                status.setMaxLines(2);
                speed.setText("");
                cancelKey.setLabel(getString(R.string.zh_play_anyway));
                playKey.setLabel(getString(R.string.zh_retry));
                playKey.setPrimary(true);
                playKey.setEnabled(true);
                return;
            }
            hero.set(1, true, false);
            status.setText(R.string.zh_data_done);
            status.setTextColor(Look.ACTIVE);
            overall.setFill(Look.ACTIVE);
            filesState.setTextColor(Look.ACTIVE);
            filesBar.setFill(Look.ACTIVE);
            speed.setText("");
            now.setText("");
            cancelKey.setVisibility(View.GONE);
            playKey.setPrimary(true);
            playKey.setEnabled(true);
        });
    }
}
