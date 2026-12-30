package personal.muse.recorder;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Uploads finished segments (and event-marker files) to the EchoDay
 * platform account the user is logged into.
 *
 * Platform key layout:
 *   <yyyy-MM-dd>/rec_<yyyy-MM-dd_HH-mm-ss>.m4a   audio segments
 *   markers/events-<yyyy-MM-dd>.jsonl           event markers (re-PUT on change)
 *   snapshot-<yyyy-MM-dd>/snap_<...>.jpg        auto snapshots (see Snapshotter)
 *
 * Segments get a local "<name>.done" marker after a successful PUT (and are
 * deleted locally when that setting is on). Marker files are tiny and are
 * simply re-uploaded whenever their size changes. While logged out nothing
 * is uploaded and nothing is deleted — files wait on the phone.
 */
public final class Uploader {
    private static final String TAG = "MuseUploader";

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "muse-uploader");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /** A file currently being written outside the service (a held self-note). */
    public static volatile File extraExcludedFile = null;

    // Live upload state, polled by MainActivity to render progress + result.
    public static volatile String currentFileName = "";
    public static volatile long currentSent = 0;
    public static volatile long currentTotal = 0;
    public static volatile int runTotal = 0;
    public static volatile int runDone = 0;
    public static volatile String lastResult = "";
    public static volatile long lastResultAt = 0;
    /** When uploads started failing continuously (0 = not failing). */
    public static volatile long failingSinceMs = 0;

    private static void markFail() {
        if (failingSinceMs == 0) failingSinceMs = System.currentTimeMillis();
    }

    private static void markOk() {
        failingSinceMs = 0;
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    private static void setResult(String msg) {
        lastResult = msg;
        lastResultAt = System.currentTimeMillis();
    }

    private static String trimErr(Exception e) {
        String m = e.getMessage();
        if (m == null) m = e.toString();
        return m.length() > 220 ? m.substring(0, 220) + "…" : m;
    }

    private Uploader() {}

    public static void kick(Context ctx) {
        final Context app = ctx.getApplicationContext();
        if (!RUNNING.compareAndSet(false, true)) return;
        EXEC.execute(() -> {
            try {
                uploadPending(app);
            } finally {
                RUNNING.set(false);
                currentFileName = "";
                currentSent = 0;
                currentTotal = 0;
            }
        });
    }

    public static int pendingCount(Context ctx) {
        return pendingFiles(ctx).length + pendingSnapshots(ctx).length;
    }

    public static long pendingBytes(Context ctx) {
        long total = 0;
        for (File f : pendingFiles(ctx)) total += f.length();
        for (File f : pendingSnapshots(ctx)) total += f.length();
        return total;
    }

    /** Snapshot JPEGs waiting for upload (same ".done" marker scheme). */
    static File[] pendingSnapshots(Context ctx) {
        File dir = Prefs.snapshotsDir(ctx);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".jpg"));
        if (files == null) return new File[0];
        File[] pending = Arrays.stream(files)
                .filter(f -> !Prefs.markerFor(f).exists())
                .toArray(File[]::new);
        Arrays.sort(pending);
        return pending;
    }

    static File[] pendingFiles(Context ctx) {
        File dir = Prefs.segmentsDir(ctx);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".m4a"));
        if (files == null) return new File[0];
        File current = RecordingService.currentSegmentFile;
        String currentPath = current == null ? null : current.getAbsolutePath();
        File note = extraExcludedFile;
        String notePath = note == null ? null : note.getAbsolutePath();
        File[] pending = Arrays.stream(files)
                .filter(f -> currentPath == null || !f.getAbsolutePath().equals(currentPath))
                .filter(f -> notePath == null || !f.getAbsolutePath().equals(notePath))
                .filter(f -> {
                    File marker = Prefs.markerFor(f);
                    if (!marker.exists()) return true;
                    // Uploaded once — unless the segment kept growing after
                    // the marker was written (it was uploaded mid-recording
                    // by an older version); then the cloud copy is a stub
                    // and the full file must be re-uploaded over it.
                    return f.lastModified() > marker.lastModified();
                })
                .toArray(File[]::new);
        Arrays.sort(pending);
        return pending;
    }

    /** True when any events file differs from its last synced size. */
    public static boolean eventsPending(Context ctx) {
        File dir = Prefs.markersDir(ctx);
        File[] files = dir.listFiles((d, name) -> name.startsWith("events-") && name.endsWith(".jsonl"));
        if (files == null) return false;
        for (File f : files) {
            if (f.length() != syncedLength(f)) return true;
        }
        return false;
    }

    private static long syncedLength(File eventsFile) {
        File s = new File(eventsFile.getParentFile(), eventsFile.getName() + ".synced");
        if (!s.exists()) return -1;
        try (Scanner sc = new Scanner(new FileInputStream(s))) {
            return sc.hasNextLong() ? sc.nextLong() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static void writeSyncedLength(File eventsFile, long len) {
        File s = new File(eventsFile.getParentFile(), eventsFile.getName() + ".synced");
        try (FileWriter w = new FileWriter(s)) {
            w.write(Long.toString(len));
        } catch (Exception ignored) {}
    }

    private static void uploadPending(Context app) {
        // Build user-facing texts in the app language, not the device's:
        // this runs on the service's application context.
        Context ctx = LocaleHelper.wrap(app);
        // Platform-only since v1.28.0: without a session there is nowhere
        // to upload to. Keep every file on the phone (not even the stub
        // cleanup below runs) and say so in the status line.
        if (!Prefs.cloudLoggedIn(app)) {
            Log.i(TAG, "Not logged into EchoDay; keeping files on device.");
            setResult(ctx.getString(R.string.up_err_not_logged_in));
            markFail();
            return;
        }
        if (!wifiOnlyAllowsUpload(app)) {
            Log.i(TAG, "Wi-Fi-only is on and current network is not unmetered Wi-Fi; postponing upload.");
            setResult(ctx.getString(R.string.up_err_wifi_only));
            return;
        }
        File[] allPending = pendingFiles(app);
        int stubCount = 0;
        List<File> real = new ArrayList<>();
        for (File f : allPending) {
            if (f.length() < 4096) {
                // Header-only stub (under a second of audio): never upload.
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                //noinspection ResultOfMethodCallIgnored
                Prefs.markerFor(f).delete();
                stubCount++;
            } else {
                real.add(f);
            }
        }
        File[] pending = real.toArray(new File[0]);
        File[] snaps = pendingSnapshots(app);
        boolean hadEvents = eventsPending(app);
        runTotal = pending.length + snaps.length;
        runDone = 0;
        if (pending.length == 0 && snaps.length == 0 && !hadEvents) {
            setResult(stubCount > 0
                    ? ctx.getString(R.string.up_no_valid_segments, stubCount)
                    : ctx.getString(R.string.up_no_pending_files));
            markOk();
            return;
        }
        for (File f : pending) {
            String name = f.getName();
            String date = dateOf(name, f);
            currentFileName = name;
            currentSent = 0;
            currentTotal = f.length();
            try {
                Backend.uploadObject(app, date + "/" + name, f, "audio/mp4",
                        guardedProgress(app));
                markDone(app, f);
                runDone++;
                Log.i(TAG, "Uploaded " + name);
            } catch (Exception e) {
                stopCloudPass(ctx, name, e);
                return; // stop this pass; a dead endpoint should not be hammered
            }
        }
        for (File f : snaps) {
            String name = f.getName();
            String date = dateOf(name, f);
            currentFileName = name;
            currentSent = 0;
            currentTotal = f.length();
            try {
                Backend.uploadObject(app, "snapshot-" + date + "/" + name, f, "image/jpeg",
                        guardedProgress(app));
                markDone(app, f);
                runDone++;
                Log.i(TAG, "Uploaded snapshot " + name);
            } catch (Exception e) {
                stopCloudPass(ctx, name, e);
                return;
            }
        }
        if (!syncEvents(app) && hadEvents) {
            if (!wifiOnlyAllowsUpload(app)) {
                setResult(ctx.getString(R.string.up_err_wifi_only));
            } else {
                setResult(ctx.getString(R.string.up_events_sync_failed, runDone));
                markFail();
            }
            return;
        }
        setResult(ctx.getString(R.string.up_done, runDone)
                + (hadEvents ? ctx.getString(R.string.up_events_synced) : "")
                + (stubCount > 0 ? ctx.getString(R.string.up_stubs_cleaned, stubCount) : ""));
        markOk();
    }


    /**
     * Handles one failed platform PUT: writes the user-facing result and
     * returns true (the pass always stops on the first failure).
     * 401/402/413 show the server's message verbatim — retrying those
     * unchanged is pointless until the user acts.
     */
    private static boolean stopCloudPass(Context ctx, String name, Exception e) {
        if (e instanceof WifiOnlyAbort) {
            Log.i(TAG, "Wi-Fi-only: network changed during upload of " + name + "; postponing.");
            setResult(ctx.getString(R.string.up_err_wifi_only));
            return true;
        }
        Log.w(TAG, "Cloud upload failed, will retry later: " + name + " (" + e.getMessage() + ")");
        if (e instanceof MuseCloud.HttpException) {
            int code = ((MuseCloud.HttpException) e).code;
            if (code == 401 || code == 402 || code == 413) {
                String msg = e.getMessage();
                setResult(ctx.getString(R.string.up_cloud_blocked,
                        msg == null || msg.isEmpty() ? ("HTTP " + code) : msg));
                markFail();
                return true;
            }
        }
        setResult(ctx.getString(R.string.up_cloud_failed, name, trimErr(e)));
        markFail();
        return true;
    }

    /** Bucket folder for a segment: the date in its name (rec_/note_), else its mtime day. */
    private static String dateOf(String name, File f) {
        if (name.startsWith("rec_") && name.length() > 14) return name.substring(4, 14);
        if (name.startsWith("note_") && name.length() > 15) return name.substring(5, 15);
        if (name.startsWith("snap_") && name.length() > 15) return name.substring(5, 15);
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(new java.util.Date(f.lastModified()));
    }

    /** Returns false when an events file failed to sync. */
    private static boolean syncEvents(Context app) {
        Context ctx = LocaleHelper.wrap(app);
        File dir = Prefs.markersDir(app);
        File[] files = dir.listFiles((d, name) -> name.startsWith("events-") && name.endsWith(".jsonl"));
        if (files == null) return true;
        Arrays.sort(files);
        for (File f : files) {
            if (f.length() == syncedLength(f)) continue;
            currentFileName = f.getName() + ctx.getString(R.string.up_events_suffix);
            currentSent = 0;
            currentTotal = f.length();
            try {
                Backend.uploadObject(app, "markers/" + f.getName(), f, "application/x-ndjson",
                        guardedProgress(app));
                writeSyncedLength(f, f.length());
                Log.i(TAG, "Synced " + f.getName());
            } catch (Exception e) {
                if (e instanceof WifiOnlyAbort) {
                    setResult(ctx.getString(R.string.up_err_wifi_only));
                    return false;
                }
                Log.w(TAG, "Event sync failed for " + f.getName() + " (" + e.getMessage() + ")");
                if (e instanceof MuseCloud.HttpException) {
                    int code = ((MuseCloud.HttpException) e).code;
                    if (code == 401 || code == 402 || code == 413) {
                        setResult(ctx.getString(R.string.up_cloud_blocked,
                                e.getMessage() == null ? ("HTTP " + code) : e.getMessage()));
                    }
                }
                return false;
            }
        }
        return true;
    }

    private static void markDone(Context app, File f) {
        try {
            File marker = Prefs.markerFor(f);
            if (!marker.exists()) {
                if (!marker.createNewFile()) {
                    Log.w(TAG, "Could not create marker for " + f.getName());
                }
            } else if (!marker.setLastModified(System.currentTimeMillis())) {
                // A re-uploaded file keeps its old marker; without a fresh
                // timestamp the pending check would keep treating the file
                // as "grew after upload" and list it as pending forever.
                Log.w(TAG, "Could not refresh marker time for " + f.getName());
            }
        } catch (Exception e) {
            Log.w(TAG, "Marker error for " + f.getName(), e);
        }
        if (Prefs.deleteAfterUpload(app)) {
            if (!f.delete()) Log.w(TAG, "Could not delete uploaded file " + f.getName());
        }
    }

    /** Thrown from the progress callback to abort a PUT mid-stream. */
    private static final class WifiOnlyAbort extends RuntimeException {}

    private static volatile long lastWifiCheckMs = 0;

    /**
     * Progress listener that also re-checks the Wi-Fi-only rule while a
     * file streams, so leaving Wi-Fi range mid-upload stops the pass
     * instead of finishing the queue on mobile data.
     */
    private static Backend.ProgressListener guardedProgress(Context app) {
        return (sent, total) -> {
            currentSent = sent;
            currentTotal = total;
            long now = System.currentTimeMillis();
            if (now - lastWifiCheckMs < 2000) return;
            lastWifiCheckMs = now;
            if (!wifiOnlyAllowsUpload(app)) throw new WifiOnlyAbort();
        };
    }

    private static boolean wifiOnlyAllowsUpload(Context ctx) {
        return !Prefs.wifiOnly(ctx) || isOnUnmeteredWifi(ctx);
    }

    /**
     * Strict Wi-Fi check. The old version only asked whether the active
     * network was NOT_METERED, which let uploads through on mobile data
     * whenever the system reported the connection as unmetered (VPN
     * tunnels, tethering, some carrier plans). Now the transport itself
     * must be Wi-Fi (or Ethernet) and unmetered; for a VPN the
     * underlying networks decide, and any cellular underlay blocks.
     */
    private static boolean isOnUnmeteredWifi(Context ctx) {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network net = cm.getActiveNetwork();
        if (net == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        if (caps == null) return false;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            if (Build.VERSION.SDK_INT >= 31) {
                java.util.List<Network> under = underlyingNetworks(caps);
                if (under == null || under.isEmpty()) return false;
                boolean wifi = false;
                for (Network u : under) {
                    NetworkCapabilities uc = cm.getNetworkCapabilities(u);
                    if (uc == null) continue;
                    if (uc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return false;
                    if (isWifiLike(uc)) wifi = true;
                }
                return wifi;
            }
            // Pre-31 cannot see under the VPN; fall back to any Wi-Fi
            // network being present and unmetered.
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && isWifiLike(nc)) return true;
            }
            return false;
        }
        return isWifiLike(caps);
    }

    /** Reflection: getUnderlyingNetworks is not in the compile SDK stubs. */
    @SuppressWarnings("unchecked")
    private static java.util.List<Network> underlyingNetworks(NetworkCapabilities caps) {
        try {
            Object r = NetworkCapabilities.class
                    .getMethod("getUnderlyingNetworks").invoke(caps);
            return (java.util.List<Network>) r;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isWifiLike(NetworkCapabilities caps) {
        return (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }
}
