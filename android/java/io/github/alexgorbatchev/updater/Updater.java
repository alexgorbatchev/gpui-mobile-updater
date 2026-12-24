package io.github.alexgorbatchev.updater;

import android.app.Activity;
import android.app.Application;
import android.app.DownloadManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.util.AtomicFile;
import android.util.Log;

import io.github.alexgorbatchev.updater.State.Reason;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Keeps an app up to date from a release manifest. It checks only when the app calls {@link #check}
 * or {@link #checkEvery}. The app draws the interface and calls {@link #install} and {@link
 * #cancel}. Create one per process and keep it for as long as the process lives.
 */
public final class Updater {
    /** The {@code <meta-data>} entry holding the manifest address. */
    public static final String MANIFEST_URL = "io.github.alexgorbatchev.updater.MANIFEST_URL";

    /** Called in order, on any thread. Must not block. */
    public interface Listener {
        void changed(State state);
    }

    /**
     * The asset with the key for encrypted releases: 32 bytes, as they are. Only the build that is
     * installed by hand contains it. That build keeps a copy, which later versions use.
     */
    public static final String KEY_ASSET = "update.key";

    private static final String TAG = "updater";
    private static final int POLL_MS = 250;

    private final Engine engine;

    public Updater(Activity activity, Listener listener) {
        Context app = activity.getApplicationContext();
        Phone phone = new Phone(app, activity);
        engine = new Engine(phone, manifestUrl(app), listener::changed);
        phone.engine = engine;
        phone.abandonAll();
        phone.keepKey();
        IntentFilter filter = new IntentFilter(phone.action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(phone, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            app.registerReceiver(phone, filter);
        }
        ((Application) app).registerActivityLifecycleCallbacks(phone);
        engine.restore();
    }

    /**
     * Check once, now, and report CHECKING followed by AVAILABLE, CURRENT or UNREACHABLE. An update
     * already on offer is reported as AVAILABLE again, even if the check fails, unless it was
     * withdrawn. Does nothing during an update.
     */
    public void check() {
        engine.check();
    }

    /**
     * Check no more often than this. The last check is remembered between runs of the app. If it is
     * old enough, the next one happens now or when the app returns to the foreground. Nothing runs
     * in the background. 0 turns the schedule off.
     */
    public void checkEvery(long milliseconds) {
        engine.checkEvery(milliseconds);
    }

    public State state() {
        return engine.state();
    }

    /**
     * Take the next step towards installing the offered release: ask for permission, open the
     * settings screen, download and install, or try again after a failure. The download goes on
     * while the app is away, even if Android ends its process. The app then installs it once it
     * runs again.
     */
    public void install() {
        engine.install();
    }

    /**
     * Stop and go back to offering the update. Android can no longer be stopped once installing.
     */
    public void cancel() {
        engine.cancel();
    }

    private static URL manifestUrl(Context app) {
        try {
            Bundle data =
                    app.getPackageManager()
                            .getApplicationInfo(app.getPackageName(), PackageManager.GET_META_DATA)
                            .metaData;
            return new URL(data == null ? null : data.getString(MANIFEST_URL));
        } catch (PackageManager.NameNotFoundException | MalformedURLException error) {
            throw new IllegalStateException("Set " + MANIFEST_URL + " in the app manifest", error);
        }
    }

    private static final class Phone extends BroadcastReceiver
            implements Engine.Device, Application.ActivityLifecycleCallbacks {
        private final Context app;
        private final PackageManager packages;
        private final PackageInstaller installer;
        private final DownloadManager downloads;
        final String action;
        Engine engine;

        private volatile Activity activity;
        // The app creates the updater while it starts, possibly after its activity resumed.
        private volatile boolean foreground = true;

        /** Android's confirmation screen, until it can be shown. */
        private Intent confirmation;

        private volatile int session = -1;

        Phone(Context app, Activity activity) {
            this.app = app;
            this.activity = activity;
            packages = app.getPackageManager();
            installer = packages.getPackageInstaller();
            downloads = app.getSystemService(DownloadManager.class);
            action = app.getPackageName() + ".UPDATE_STATUS";
        }

        /** Sessions outlive the process, along with the space they take. */
        void abandonAll() {
            for (PackageInstaller.SessionInfo info : installer.getMySessions()) {
                drop(info.getSessionId());
            }
        }

        private void drop(int id) {
            try {
                installer.abandonSession(id);
            } catch (RuntimeException error) {
                // Android has already finished with it.
                log("Session " + id + " is gone", error);
            }
        }

        private AtomicFile keyFile() {
            return new AtomicFile(
                    new File(app.getNoBackupFilesDir(), "io.github.alexgorbatchev.updater.key"));
        }

        /** Copy the key out of the app, because the next version comes without it. */
        void keepKey() {
            byte[] key = new byte[Encryption.KEY_BYTES];
            try (InputStream asset = app.getAssets().open(KEY_ASSET)) {
                new DataInputStream(asset).readFully(key);
                if (asset.read() >= 0) throw new IOException("The key is too long");
            } catch (FileNotFoundException error) {
                // Every version but the first.
                return;
            } catch (IOException error) {
                log("Cannot read " + KEY_ASSET, error);
                return;
            }
            // A build that was installed by hand is also the way to replace a wrong key.
            if (Arrays.equals(key, key())) return;
            AtomicFile file = keyFile();
            FileOutputStream out = null;
            try {
                out = file.startWrite();
                out.write(key);
                file.finishWrite(out);
            } catch (IOException error) {
                file.failWrite(out);
                log("Cannot keep the key", error);
            }
        }

        @Override
        public byte[] key() {
            try {
                byte[] key = keyFile().readFully();
                return key.length == Encryption.KEY_BYTES ? key : null;
            } catch (IOException error) {
                return null;
            }
        }

        private PackageInfo installed() {
            try {
                return packages.getPackageInfo(app.getPackageName(), signatureFlags());
            } catch (PackageManager.NameNotFoundException error) {
                throw new IllegalStateException(error);
            }
        }

        // Android 9 leaves signingInfo empty for a package file, so ask for both forms.
        @SuppressWarnings("deprecation")
        private static int signatureFlags() {
            return PackageManager.GET_SIGNATURES
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                            ? PackageManager.GET_SIGNING_CERTIFICATES
                            : 0);
        }

        @SuppressWarnings("deprecation")
        private static Set<Signature> signers(PackageInfo info) {
            Signature[] signers = info.signatures;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
                signers = info.signingInfo.getApkContentsSigners();
            }
            return signers == null ? new HashSet<>() : new HashSet<>(Arrays.asList(signers));
        }

        @SuppressWarnings("deprecation")
        private static long version(PackageInfo info) {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? info.getLongVersionCode()
                    : info.versionCode;
        }

        @Override
        public long versionCode() {
            return version(installed());
        }

        @Override
        public int sdk() {
            return Build.VERSION.SDK_INT;
        }

        @Override
        public String[] abis() {
            return Build.SUPPORTED_ABIS;
        }

        @Override
        public File directory() {
            File directory = new File(app.getCacheDir(), "updates");
            directory.mkdirs();
            return directory;
        }

        @Override
        public File installedApk() {
            return new File(app.getApplicationInfo().sourceDir);
        }

        @Override
        public long now() {
            return System.currentTimeMillis();
        }

        private SharedPreferences memory() {
            return app.getSharedPreferences(
                    "io.github.alexgorbatchev.updater", Context.MODE_PRIVATE);
        }

        @Override
        public long checkedAt() {
            return memory().getLong("checkedAt", 0);
        }

        @Override
        public String manifest() {
            return memory().getString("manifest", null);
        }

        @Override
        public void remember(long checkedAt, String manifest) {
            memory().edit().putLong("checkedAt", checkedAt).putString("manifest", manifest).apply();
        }

        @Override
        public boolean canInstall() {
            return packages.canRequestPackageInstalls();
        }

        @Override
        public void requestPermission() {
            show(
                    new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", app.getPackageName(), null)));
        }

        private void show(Intent intent) {
            try {
                activity.startActivity(intent);
            } catch (RuntimeException error) {
                log("Cannot open " + intent.getAction(), error);
            }
        }

        // Android freezes an app soon after the user leaves it and closes its connections, so a
        // download of our own would stop. DownloadManager's belongs to the system and goes on.
        @Override
        public void fetch(Release release) throws UpdateException {
            if (fetching(release)) return;
            discard();
            DownloadManager.Request request =
                    new DownloadManager.Request(Uri.parse(release.url.toString()))
                            .setTitle(app.getApplicationInfo().loadLabel(packages))
                            .setDescription(release.versionName)
                            .setMimeType(
                                    release.base == null && !release.encrypted
                                            ? "application/vnd.android.package-archive"
                                            : "application/octet-stream");
            try {
                long id = downloads.enqueue(request);
                memory().edit().putLong("download", id).putString("sha256", release.sha256).apply();
            } catch (RuntimeException error) {
                // The user can turn the system's download app off.
                throw new UpdateException(Reason.SYSTEM, "Android refused the download", error);
            }
        }

        @Override
        public boolean fetching(Release release) {
            return release.sha256.equals(memory().getString("sha256", null));
        }

        @Override
        public void discard() {
            long id = memory().getLong("download", -1);
            if (id < 0) return;
            memory().edit().remove("download").remove("sha256").apply();
            try {
                downloads.remove(id);
            } catch (RuntimeException error) {
                log("Cannot remove download " + id, error);
            }
        }

        @Override
        public boolean receive(Release release, File target, Engine.Progress progress)
                throws UpdateException {
            long id = memory().getLong("download", -1);
            DownloadManager.Query query = new DownloadManager.Query().setFilterById(id);
            while (true) {
                int status;
                int reason;
                long done;
                try (Cursor row = downloads.query(query)) {
                    if (row == null || !row.moveToFirst()) return false;
                    status = number(row, DownloadManager.COLUMN_STATUS);
                    reason = number(row, DownloadManager.COLUMN_REASON);
                    done =
                            row.getLong(
                                    row.getColumnIndexOrThrow(
                                            DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                } catch (RuntimeException error) {
                    throw new UpdateException(Reason.SYSTEM, "Cannot follow the download", error);
                }
                if (done > release.size) {
                    throw new UpdateException(Reason.DAMAGED, "Download is too large", null);
                }
                if (!progress.at(done)) return false;
                if (status == DownloadManager.STATUS_FAILED) {
                    throw new UpdateException(cause(reason), "Download failed: " + reason, null);
                }
                if (status == DownloadManager.STATUS_SUCCESSFUL) break;
                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException error) {
                    throw new UpdateException(Reason.SYSTEM, "Interrupted", error);
                }
            }
            try (InputStream in =
                            new ParcelFileDescriptor.AutoCloseInputStream(
                                    downloads.openDownloadedFile(id));
                    OutputStream out = new FileOutputStream(target)) {
                copy(in, out);
            } catch (IOException error) {
                throw new UpdateException(Reason.STORAGE, "Cannot keep the download", error);
            }
            return true;
        }

        private static int number(Cursor row, String column) {
            return row.getInt(row.getColumnIndexOrThrow(column));
        }

        private static Reason cause(int error) {
            switch (error) {
                case DownloadManager.ERROR_INSUFFICIENT_SPACE:
                case DownloadManager.ERROR_DEVICE_NOT_FOUND:
                case DownloadManager.ERROR_FILE_ERROR:
                    return Reason.STORAGE;
                default:
                    return Reason.NETWORK;
            }
        }

        private static void copy(InputStream in, OutputStream out) throws IOException {
            byte[] buffer = new byte[64 << 10];
            for (int n; (n = in.read(buffer)) >= 0; ) out.write(buffer, 0, n);
        }

        @Override
        public void verify(File apk, Release release) throws UpdateException {
            PackageInfo found = packages.getPackageArchiveInfo(apk.getPath(), signatureFlags());
            if (found == null) throw rejected("Not a package");
            PackageInfo installed = installed();
            if (!installed.packageName.equals(found.packageName)) throw rejected("Another app");
            if (version(found) != release.versionCode || version(found) <= version(installed)) {
                throw rejected("Version " + version(found));
            }
            Set<Signature> signers = signers(found);
            if (signers.isEmpty() || !signers.equals(signers(installed))) {
                throw rejected("Another signer");
            }
        }

        private static UpdateException rejected(String why) {
            return new UpdateException(Reason.REJECTED, why, null);
        }

        // Copying takes a while. Holding the lock here would stall the main thread.
        @Override
        public void install(File apk) throws UpdateException {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(app.getPackageName());
            params.setSize(apk.length());
            params.setInstallReason(PackageManager.INSTALL_REASON_USER);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // The user already agreed inside the app. Android decides whether that is enough.
                params.setRequireUserAction(
                        PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            }
            try {
                session = installer.createSession(params);
                try (PackageInstaller.Session open = installer.openSession(session)) {
                    try (InputStream in = new FileInputStream(apk);
                            OutputStream out = open.openWrite("base.apk", 0, apk.length())) {
                        copy(in, out);
                        open.fsync(out);
                    }
                    open.commit(results().getIntentSender());
                }
            } catch (IOException error) {
                abandon();
                throw new UpdateException(Reason.STORAGE, "Cannot stage the package", error);
            } catch (RuntimeException error) {
                abandon();
                throw new UpdateException(Reason.SYSTEM, "Android refused the package", error);
            }
        }

        private PendingIntent results() {
            Intent intent = new Intent(action).setPackage(app.getPackageName());
            // Android adds the outcome to this intent, so it has to stay mutable.
            int mutable =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
            return PendingIntent.getBroadcast(
                    app, session, intent, PendingIntent.FLAG_UPDATE_CURRENT | mutable);
        }

        @Override
        public synchronized void abandon() {
            confirmation = null;
            if (session >= 0) drop(session);
            session = -1;
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context context, Intent intent) {
            int status =
                    intent.getIntExtra(
                            PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            synchronized (this) {
                int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
                if (id < 0 || id != session) return;
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                } else {
                    session = -1;
                    confirmation = null;
                }
            }
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                engine.confirming();
                confirm();
                return;
            }
            Log.i(TAG, status + " " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            engine.finished(reason(status));
        }

        private static Reason reason(int status) {
            switch (status) {
                case PackageInstaller.STATUS_SUCCESS:
                case PackageInstaller.STATUS_FAILURE_ABORTED:
                    return Reason.NONE;
                case PackageInstaller.STATUS_FAILURE_BLOCKED:
                    return Reason.BLOCKED;
                case PackageInstaller.STATUS_FAILURE_CONFLICT:
                case PackageInstaller.STATUS_FAILURE_INVALID:
                    return Reason.REJECTED;
                case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                    return Reason.INCOMPATIBLE;
                case PackageInstaller.STATUS_FAILURE_STORAGE:
                    return Reason.STORAGE;
                default:
                    return Reason.SYSTEM;
            }
        }

        /** Android ignores screens opened from the background, so wait for the app to return. */
        private synchronized void confirm() {
            if (confirmation == null || !foreground) return;
            Intent intent = confirmation;
            confirmation = null;
            show(intent);
        }

        @Override
        public void log(String message, Throwable error) {
            Log.w(TAG, message + ": " + error);
        }

        @Override
        public void onActivityResumed(Activity resumed) {
            activity = resumed;
            foreground = true;
            confirm();
            engine.resumed();
        }

        @Override
        public void onActivityPaused(Activity paused) {
            if (paused == activity) foreground = false;
        }

        @Override
        public void onActivityCreated(Activity created, Bundle state) {}

        @Override
        public void onActivityStarted(Activity started) {}

        @Override
        public void onActivityStopped(Activity stopped) {}

        @Override
        public void onActivitySaveInstanceState(Activity saved, Bundle state) {}

        @Override
        public void onActivityDestroyed(Activity destroyed) {}
    }
}
