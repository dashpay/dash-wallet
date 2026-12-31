/*
 * Copyright 2011-2015 the original author or authors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.util;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bitcoinj.wallet.Wallet;
import org.dash.wallet.common.util.Bluetooth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Charsets;
import com.google.common.base.Joiner;
import com.google.common.base.Strings;

import org.dash.wallet.common.Configuration;
import de.schildbach.wallet.Constants;
import de.schildbach.wallet.WalletApplication;
import de.schildbach.wallet.service.PackageInfoProvider;
import de.schildbach.wallet_test.BuildConfig;

import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.os.PowerManager;

import androidx.core.app.ActivityManagerCompat;

/**
 * @author Andreas Schildbach
 */
public class CrashReporter {
    private static final String BACKGROUND_TRACES_FILENAME = "background.trace";
    private static final String CRASH_TRACE_FILENAME = "crash.trace";

    /** As long as the log files are kept. */
    static final long TRACE_RETENTION_MS = TimeUnit.DAYS.toMillis(LogFiles.MAX_HISTORY_DAYS);

    private static File backgroundTracesFile;
    private static File crashTraceFile;

    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    /** A file name that holds exactly one number of at most 18 digits (it must fit a long). */
    private static final Pattern NUMBERED_NAME = Pattern.compile("(\\D*)(\\d{1,18})(\\D*)");
    static final int MIN_SERIES_FILES = 5;
    static final int MAX_LISTED_FILES = 50;

    private static final Logger log = LoggerFactory.getLogger(CrashReporter.class);

    public static void init(final File cacheDir) {
        backgroundTracesFile = new File(cacheDir, BACKGROUND_TRACES_FILENAME);
        crashTraceFile = new File(cacheDir, CRASH_TRACE_FILENAME);

        Thread.setDefaultUncaughtExceptionHandler(new ExceptionHandler(Thread.getDefaultUncaughtExceptionHandler()));
    }

    /**
     * The saved background traces, oldest first, for a report made at {@code now}. The app cannot tell
     * whether a report was really sent, so each report gets them again until {@link #TRACE_RETENTION_MS}
     * after the first one, as it does the log files. The current file is set aside, so that new traces go
     * to a new file and an old one can expire.
     */
    public static List<File> savedBackgroundTraces(final long now) {
        final File dir = backgroundTracesFile.getParentFile();
        final String prefix = BACKGROUND_TRACES_FILENAME + ".";
        final File[] earlier = dir.listFiles((parent, name) -> name.startsWith(prefix));
        if (earlier != null)
            for (final File trace : earlier)
                if (now - trace.lastModified() > TRACE_RETENTION_MS)
                    trace.delete();
        synchronized (backgroundTracesFile) {
            if (backgroundTracesFile.exists()) {
                final File aside = new File(dir, prefix + now + "." + UUID.randomUUID());
                // Its age counts from this report.
                if (!backgroundTracesFile.renameTo(aside) || !aside.setLastModified(now))
                    log.warn("could not set the saved background traces aside");
            }
        }
        final File[] traces = dir.listFiles((parent, name) -> name.startsWith(prefix));
        if (traces == null)
            return Collections.emptyList();
        Arrays.sort(traces);
        return Arrays.asList(traces);
    }

    public static boolean hasSavedCrashTrace() {
        return crashTraceFile.exists();
    }

    public static void appendSavedCrashTrace(final Appendable report) throws IOException {
        BufferedReader reader = null;

        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(crashTraceFile), Charsets.UTF_8));
            copy(reader, report);
        } finally {
            if (reader != null)
                reader.close();

            crashTraceFile.delete();
        }
    }

    private static void copy(final BufferedReader in, final Appendable out) throws IOException {
        while (true) {
            final String line = in.readLine();
            if (line == null)
                break;

            out.append(line).append('\n');
        }
    }

    public static void appendDeviceInfo(final Appendable report, final Context context) throws IOException {
        final Resources res = context.getResources();
        final android.content.res.Configuration config = res.getConfiguration();
        final ActivityManager activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        final DevicePolicyManager devicePolicyManager = (DevicePolicyManager) context
                .getSystemService(Context.DEVICE_POLICY_SERVICE);

        report.append("Device Model: " + Build.MODEL + "\n");
        report.append("Android Version: " + Build.VERSION.RELEASE + "\n");
        report.append("Android security patch level: ").append(Build.VERSION.SECURITY_PATCH).append("\n");
        report.append("ABIs: ").append(Joiner.on(", ").skipNulls().join(Strings.emptyToNull(Build.CPU_ABI),
                Strings.emptyToNull(Build.CPU_ABI2))).append("\n");
        report.append("Board: " + Build.BOARD + "\n");
        report.append("Brand: " + Build.BRAND + "\n");
        report.append("Device: " + Build.DEVICE + "\n");
        report.append("Display: " + Build.DISPLAY + "\n");
        report.append("Finger Print: " + Build.FINGERPRINT + "\n");
        report.append("Host: " + Build.HOST + "\n");
        report.append("ID: " + Build.ID + "\n");
        report.append("Product: " + Build.PRODUCT + "\n");
        report.append("Tags: " + Build.TAGS + "\n");
        report.append("Time: " + Build.TIME + "\n");
        report.append("Type: " + Build.TYPE + "\n");
        report.append("User: " + Build.USER + "\n");
        // The fields support reads; Configuration.toString() adds a long tail of vendor fields.
        report.append("Configuration: locales " + config.getLocales().toLanguageTags() + ", font scale "
                + config.fontScale + ", sw" + config.smallestScreenWidthDp + "dp w" + config.screenWidthDp + "dp h"
                + config.screenHeightDp + "dp, " + config.densityDpi + "dpi, "
                + (config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE ? "land" : "port")
                + ((config.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        == android.content.res.Configuration.UI_MODE_NIGHT_YES ? ", night" : "")
                + "\n");
        report.append("Screen Layout: size "
                + (config.screenLayout & android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK) + " long "
                + (config.screenLayout & android.content.res.Configuration.SCREENLAYOUT_LONG_MASK) + "\n");
        report.append("Display Metrics: " + res.getDisplayMetrics() + "\n");
        report.append("Memory Class: " + activityManager.getMemoryClass() + "/" + activityManager.getLargeMemoryClass()
                + (ActivityManagerCompat.isLowRamDevice(activityManager) ? " (low RAM device)" : "") + "\n");
        report.append("Storage Encryption Status: " + devicePolicyManager.getStorageEncryptionStatus() + "\n");
        report.append("Bluetooth MAC: " + bluetoothMac() + "\n");
        report.append("Runtime: ").append(System.getProperty("java.vm.name")).append(" ")
                .append(System.getProperty("java.vm.version")).append("\n");
    }

    private static String bluetoothMac() {
        try {
            return Bluetooth.getAddress(BluetoothAdapter.getDefaultAdapter());
        } catch (final Exception x) {
            return x.getMessage();
        }
    }

    public static void appendInstalledPackages(final Appendable report, final Context context) throws IOException {
        final PackageManager pm = context.getPackageManager();
        final List<PackageInfo> installedPackages = pm.getInstalledPackages(0);

        // sort by package name
        Collections.sort(installedPackages, new Comparator<PackageInfo>() {
            @Override
            public int compare(final PackageInfo lhs, final PackageInfo rhs) {
                return lhs.packageName.compareTo(rhs.packageName);
            }
        });

        for (final PackageInfo p : installedPackages)
            report.append(String.format(Locale.US, "%s %s (%d) - %tF %tF\n", p.packageName, p.versionName,
                    p.versionCode, p.firstInstallTime, p.lastUpdateTime));
    }

    public static void appendApplicationInfo(
            final Appendable report,
            final PackageInfoProvider packageInfoProvider,
            final Configuration configuration,
            final Wallet wallet,
            final PowerManager powerManager,
            final String lastBlockSeen
    ) throws IOException {
        final PackageInfo pi = packageInfoProvider.getPackageInfo();
        final Calendar calendar = new GregorianCalendar(UTC);

        report.append("Version: " + pi.versionName + " (" + pi.versionCode + ")\n");
        report.append("APK Hash: ").append(packageInfoProvider.apkHash().toString()).append("\n");
        report.append("Package: " + pi.packageName + "\n");
        String installer = packageInfoProvider.getInstallerPackageName();
        report.append("Installer: " + (installer != null ? installer : "manual") + "\n");
        report.append("Test/Prod: " + (Constants.IS_PROD_BUILD ? "prod" : "test") + "\n");
        report.append("Flavor: " + BuildConfig.FLAVOR + "\n");
        report.append("Build Type: " + BuildConfig.BUILD_TYPE + "\n");
        report.append("Target SDK: " + pi.applicationInfo.targetSdkVersion + "\n");
        final boolean isIgnoringBatteryOptimization =
                powerManager.isIgnoringBatteryOptimizations(packageInfoProvider.getPackageInfo().packageName);
        report.append("Battery optimization: ").append(isIgnoringBatteryOptimization ? "no" : "yes").append("\n");
        report.append("Timezone: " + TimeZone.getDefault().getID() + "\n");
        calendar.setTimeInMillis(System.currentTimeMillis());
        report.append("Current Time: " + String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar) + "\n");
        calendar.setTimeInMillis(WalletApplication.TIME_CREATE_APPLICATION);
        report.append(
                "Time of app launch: " + String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar) + "\n");
        calendar.setTimeInMillis(pi.lastUpdateTime);
        report.append(
                "Time of last update: " + String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar) + "\n");
        calendar.setTimeInMillis(pi.firstInstallTime);
        report.append("Time of first install: " + String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar)
                + "\n");
        final long lastBackupTime = configuration.getLastBackupTime();
        calendar.setTimeInMillis(lastBackupTime);
        report.append("Time of backup: "
                + (lastBackupTime > 0 ? String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar) : "none")
                + "\n");
        final long lastBackupSeedTime = configuration.getLastBackupSeedTime();
        calendar.setTimeInMillis(lastBackupSeedTime);
        report.append("Time of seed backup: "
                + (lastBackupSeedTime > 0 ? String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar) : "none")
                + "\n");
        final long lastEncryptKeysTime = configuration.getLastEncryptKeysTime();
        calendar.setTimeInMillis(lastEncryptKeysTime);
        report.append("Time of last encrypt keys: ").append(lastEncryptKeysTime > 0 ? String.format(Locale.US, "%tF " +
                "%tT %tZ", calendar, calendar, calendar) :
                "none").append("\n");
        final long lastBlockchainResetTime = configuration.getLastBlockchainResetTime();
        calendar.setTimeInMillis(lastBlockchainResetTime);
        report.append("Time of last blockchain reset: ").append(lastBlockchainResetTime > 0
                ? String.format(Locale.US, "%tF %tT %tZ", calendar, calendar, calendar) : "none").append("\n");
        report.append("Network: " + Constants.NETWORK_PARAMETERS.getId() + "\n");
        if (wallet != null) {
            report.append("Encrypted: " + wallet.isEncrypted() + "\n");
        } else {
            // Degraded launch: the wallet protobuf failed to load (or safe mode
            // skipped it) — the report must still go out.
            report.append("Wallet: NOT LOADED (degraded launch — load failed or was skipped by safe mode)\n");
        }
        report.append("Last block seen: ").append(lastBlockSeen).append("\n");

        report.append("Databases:");
        for (final String db : packageInfoProvider.getDatabases())
            report.append(" " + db);
        report.append("\n");

        final File filesDir = packageInfoProvider.getFilesDir();
        report.append("\nContents of FilesDir " + filesDir + ":\n");
        appendDir(report, filesDir, 0);
        report.append("free/usable space: ").append(Long.toString(filesDir.getFreeSpace() / 1024))
                .append("/").append(Long.toString(filesDir.getUsableSpace() / 1024)).append(" kB\n");
    }

    /**
     * Lists a directory tree for the report, sorted by name. Two kinds of bulk content get one summary line
     * instead of a line per file, so storage that grows with the chain (the SDK's segment_NNNNNN.dat files)
     * cannot bury the rest of the report:
     * a series of at least {@link #MIN_SERIES_FILES} files whose names differ only in one number, and the
     * remaining files of a directory that holds more than {@link #MAX_LISTED_FILES} of them.
     */
    static void appendDir(final Appendable report, final File file, final int indent) throws IOException {
        appendIndent(report, indent);
        report.append(String.format(Locale.US, "%s %8d  %s\n", formatTime(file.lastModified()), file.length(),
                file.getName()));

        final File[] children = file.listFiles();
        if (children == null)
            return;
        Arrays.sort(children, (lhs, rhs) -> lhs.getName().compareTo(rhs.getName()));

        // Group the numbered files by what surrounds the number ("segment_" + ".dat").
        final Map<String, List<File>> series = new HashMap<>();
        for (final File child : children) {
            final String key = seriesKey(child);
            if (key != null)
                series.computeIfAbsent(key, k -> new ArrayList<>()).add(child);
        }
        final List<File> others = new ArrayList<>();
        for (final File child : children) {
            final String key = seriesKey(child);
            if (!child.isDirectory() && (key == null || series.get(key).size() < MIN_SERIES_FILES))
                others.add(child);
        }
        final boolean summarizeOthers = others.size() > MAX_LISTED_FILES;

        final Set<String> summarized = new HashSet<>();
        boolean othersSummarized = false;
        for (final File child : children) {
            final String key = seriesKey(child);
            if (child.isDirectory()) {
                appendDir(report, child, indent + 1);
            } else if (key != null && series.get(key).size() >= MIN_SERIES_FILES) {
                if (summarized.add(key))
                    appendSummary(report, indent + 1, series.get(key), true);
            } else if (!summarizeOthers) {
                appendDir(report, child, indent + 1);
            } else if (!othersSummarized) {
                othersSummarized = true;
                appendSummary(report, indent + 1, others, false);
            }
        }
    }

    /** The name with its number cut out, or null for a directory or a name that is not exactly one number. */
    private static String seriesKey(final File file) {
        if (file.isDirectory())
            return null;
        final Matcher matcher = NUMBERED_NAME.matcher(file.getName());
        return matcher.matches() ? matcher.group(1) + '\0' + matcher.group(3) : null;
    }

    private static long seriesNumber(final File file) {
        final Matcher matcher = NUMBERED_NAME.matcher(file.getName());
        return matcher.matches() ? Long.parseLong(matcher.group(2)) : 0;
    }

    /** One line for many files: the count, the total size, the name range and the modified-time range. */
    private static void appendSummary(final Appendable report, final int indent, final List<File> files,
            final boolean numbered) throws IOException {
        File first = files.get(0);
        File last = first;
        long totalSize = 0;
        long oldest = Long.MAX_VALUE;
        long newest = Long.MIN_VALUE;
        for (final File f : files) {
            // Numbered files are ranged by their number; the rest arrive sorted by name.
            if (numbered && seriesNumber(f) < seriesNumber(first))
                first = f;
            if (!numbered || seriesNumber(f) > seriesNumber(last))
                last = f;
            totalSize += f.length();
            final long modified = f.lastModified();
            oldest = Math.min(oldest, modified);
            newest = Math.max(newest, modified);
        }
        appendIndent(report, indent);
        report.append(String.format(Locale.US, "%d files, %d bytes, %s .. %s, modified %s .. %s\n", files.size(),
                totalSize, first.getName(), last.getName(), formatTime(oldest), formatTime(newest)));
    }

    private static void appendIndent(final Appendable report, final int indent) throws IOException {
        for (int i = 0; i < indent; i++)
            report.append("  - ");
    }

    private static String formatTime(final long millis) {
        final Calendar calendar = new GregorianCalendar(UTC);
        calendar.setTimeInMillis(millis);
        return String.format(Locale.US, "%tF %tT", calendar, calendar);
    }

    public static void saveBackgroundTrace(final Throwable throwable, final PackageInfo packageInfo) {
        synchronized (backgroundTracesFile) {
            PrintWriter writer = null;

            try {
                writer = new PrintWriter(
                        new OutputStreamWriter(new FileOutputStream(backgroundTracesFile, true), Charsets.UTF_8));

                final Calendar now = new GregorianCalendar(UTC);
                writer.println(String.format(Locale.US, "\n--- collected at %tF %tT %tZ on version %s (%d) ---\n", now, now,
                        now, packageInfo.versionName, packageInfo.versionCode));
                appendTrace(writer, throwable);
            } catch (final IOException x) {
                log.error("problem writing background trace", x);
            } finally {
                if (writer != null)
                    writer.close();
            }
        }
    }

    private static void appendTrace(final PrintWriter writer, final Throwable throwable) {
        throwable.printStackTrace(writer);
        // If the exception was thrown in a background thread inside
        // AsyncTask, then the actual exception can be found with getCause
        Throwable cause = throwable.getCause();
        while (cause != null) {
            writer.println("\nCause:\n");
            cause.printStackTrace(writer);
            cause = cause.getCause();
        }
    }

    private static class ExceptionHandler implements Thread.UncaughtExceptionHandler {
        private final Thread.UncaughtExceptionHandler previousHandler;

        public ExceptionHandler(final Thread.UncaughtExceptionHandler previousHandler) {
            this.previousHandler = previousHandler;
        }

        @Override
        public synchronized void uncaughtException(final Thread t, final Throwable exception) {
            log.warn("crashing because of uncaught exception", exception);

            try {
                saveCrashTrace(exception);
            } catch (final IOException x) {
                log.info("problem writing crash trace", x);
            }

            previousHandler.uncaughtException(t, exception);
        }

        private void saveCrashTrace(final Throwable throwable) throws IOException {
            final PrintWriter writer = new PrintWriter(
                    new OutputStreamWriter(new FileOutputStream(crashTraceFile), Charsets.UTF_8));
            appendTrace(writer, throwable);
            writer.close();
        }
    }
}
