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

package de.schildbach.wallet;

import android.app.Activity;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.StrictMode;
import androidx.preference.PreferenceManager;
import android.text.format.DateUtils;
import android.util.Log;
import android.webkit.CookieManager;
import android.widget.Toast;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.RequiresApi;
import androidx.annotation.StringRes;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.hilt.work.HiltWorkerFactory;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import androidx.multidex.MultiDexApplication;
import androidx.work.WorkManager;

import com.appsflyer.AppsFlyerLib;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.api.client.util.Lists;
import com.google.common.base.Stopwatch;
import com.google.firebase.FirebaseApp;

import org.bitcoinj.core.Address;
import org.bitcoinj.core.Coin;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.params.RegTestParams;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.TransactionBag;
import org.bitcoinj.core.TransactionOutPoint;
import org.bitcoinj.core.VerificationException;
import org.bitcoinj.crypto.LinuxSecureRandom;
import org.bitcoinj.utils.Threading;
import org.bitcoinj.wallet.AuthenticationKeyChain;
import org.bitcoinj.wallet.CoinSelector;
import org.bitcoinj.wallet.Protos;
import org.bitcoinj.wallet.UnreadableWalletException;
import org.bitcoinj.wallet.Wallet;
import org.bitcoinj.wallet.WalletEx;
import org.bitcoinj.wallet.WalletExtension;
import org.bitcoinj.wallet.WalletProtobufSerializer;
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension;
import org.bitcoinj.wallet.authentication.AuthenticationKeyUsage;
import org.conscrypt.Conscrypt;
import org.dash.wallet.common.AutoLogoutTimerHandler;
import org.dash.wallet.common.Configuration;
import org.dash.wallet.common.InteractionAwareActivity;
import de.schildbach.wallet.data.TransactionSetFingerprint;
import de.schildbach.wallet.data.WalletChangeCounter;
import de.schildbach.wallet.data.WalletData;
import org.dash.wallet.common.data.OnboardingState;
import org.dash.wallet.common.data.WalletUIConfig;
import org.dash.wallet.common.integrations.ExchangeIntegrationProvider;
import org.dash.wallet.common.services.ReceiveAddressUnavailableException;
import org.dash.wallet.common.services.TransactionMetadataProvider;
import org.dash.wallet.common.services.analytics.AnalyticsService;
import org.dash.wallet.common.transactions.TransactionWrapperFactory;
import de.schildbach.wallet.transactions.WalletTransactionFilter;
import org.dash.wallet.common.transactions.TransactionWrapper;
import org.dash.wallet.features.exploredash.ExploreSyncWorker;
import org.dash.wallet.integrations.coinbase.service.CoinBaseClientConstants;

import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import ch.qos.logback.core.util.FileSize;
import de.schildbach.wallet.security.SecurityInitializer;
import de.schildbach.wallet.service.PeriodicAlarmTier;
import de.schildbach.wallet.service.BlockchainStateDataProvider;
import de.schildbach.wallet.service.TxDisplayCacheService;
import de.schildbach.wallet.service.DashSystemService;
import de.schildbach.wallet.service.PackageInfoProvider;
import de.schildbach.wallet.service.WalletFactory;
import de.schildbach.wallet.service.platform.IdentityRepository;
import de.schildbach.wallet.service.platform.TopUpRepository;
import de.schildbach.wallet.service.platform.work.TransactionMetadataSaveQueue;
import de.schildbach.wallet.service.platform.sdk.CutoverCoordinator;
import de.schildbach.wallet.service.platform.sdk.CutoverDebugReadout;
import de.schildbach.wallet.service.platform.sdk.CutoverEvidenceCollector;
import de.schildbach.wallet.service.platform.sdk.L1ShadowDebugReset;
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService;
import de.schildbach.wallet.service.platform.sdk.PaidContactAddressStore;
import de.schildbach.wallet.transactions.MasternodeObserver;
import de.schildbach.wallet.transactions.WalletBalanceObserver;
import de.schildbach.wallet.ui.OnboardingActivityKt;
import de.schildbach.wallet.ui.buy_sell.LiquidClient;
import org.dash.wallet.integrations.uphold.api.UpholdClient;
import org.dash.wallet.integrations.uphold.data.UpholdConstants;
import de.schildbach.wallet.payments.MaxOutputAmountCoinSelector;
import org.dash.wallet.integrations.maya.api.SwapTrackingService;
import org.dash.wallet.integrations.uphold.utils.UpholdConfig;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.GeneralSecurityException;
import java.security.Security;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.inject.Inject;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.android.LogcatAppender;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import dagger.hilt.android.HiltAndroidApp;
import de.schildbach.wallet.security.SecurityGuard;
import de.schildbach.wallet.service.BlockchainService;
import de.schildbach.wallet.service.BlockchainServiceImpl;
import de.schildbach.wallet.service.BlockchainSyncJobService;
import de.schildbach.wallet.service.platform.PlatformSyncService;
import de.schildbach.wallet.transactions.TransactionWrapperHelper;
import de.schildbach.wallet.service.RestartService;
import de.schildbach.wallet.transactions.WalletObserver;
import de.schildbach.wallet.ui.dashpay.HistoryHeaderAdapter;
import de.schildbach.wallet.ui.dashpay.PlatformRepo;
import de.schildbach.wallet.transactions.WalletMostRecentTransactionsObserver;
import de.schildbach.wallet.security.PinRetryController;
import de.schildbach.wallet.util.AllowLockTimeRiskAnalysis;
import de.schildbach.wallet.util.AnrSupervisor;
import de.schildbach.wallet.util.AtomicFileWriter;
import de.schildbach.wallet.util.CrashReporter;
import de.schildbach.wallet.util.DeferredWalletLoad;
import de.schildbach.wallet.util.FriendKeyChainLookahead;
import de.schildbach.wallet.util.LogMarkerFilter;
import de.schildbach.wallet.util.MnemonicCodeExt;
import de.schildbach.wallet.util.ProcessExitReasons;
import de.schildbach.wallet.util.BackupReplacementState;
import de.schildbach.wallet.util.RecoveryResetState;
import de.schildbach.wallet.util.SafeModeRetryWaiters;
import de.schildbach.wallet.util.StartupBreadcrumbs;
import de.schildbach.wallet.util.ThreadCpuSampler;
import de.schildbach.wallet.util.WalletFileSizeGuard;
import de.schildbach.wallet.util.WalletSaveTracker;
import de.schildbach.wallet.util.WalletLoadBudget;
import de.schildbach.wallet.util.WalletWipeState;
import de.schildbach.wallet_test.BuildConfig;
import de.schildbach.wallet_test.R;
import kotlin.Deprecated;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.jvm.functions.Function1;
import kotlinx.coroutines.flow.Flow;
import kotlinx.coroutines.flow.FlowKt;
import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.coroutines.flow.StateFlow;
import kotlinx.coroutines.flow.StateFlowKt;

/**
 * @author Andreas Schildbach
 */
@HiltAndroidApp
public class WalletApplication extends MultiDexApplication
        implements androidx.work.Configuration.Provider, AutoLogoutTimerHandler, WalletData {
    private static WalletApplication instance;
    private Configuration config;
    private ActivityManager activityManager;
    private final List<Function1<? super Continuation<? super Unit>, ?>> wipeListeners = new ArrayList<>();

    private boolean basicWalletInitializationFinished = false;

    private Intent blockchainServiceIntent;

    private File walletFile;
    private Wallet wallet;
    private final WalletChangeCounter walletChangeCounter = new WalletChangeCounter();

    /**
     * The wallet whose primary is on disk: the one parsed from
     * {@link #walletFile}, or the last one {@link #protobufSerializeWallet}
     * saved there. {@link #setWallet} installs a replacement WITHOUT
     * committing it; the first primary save of it does — normally
     * {@link #saveWalletAndFinalizeInitialization}'s, but an ordinary
     * {@link #saveWallet} (the blockchain service's shutdown save) can get
     * there first, so every first commit records the replacement's backup
     * obligation before writing (see {@link #protobufSerializeWallet}). A key backup is published only from the committed
     * wallet ({@link #writeKeyBackupProto}), so it never holds a wallet whose
     * primary is not on disk — a recovery from it could otherwise come back
     * as a wallet the user never finished setting up, without the imported
     * keys of the one that was really saved (review, PR #1576). Written and
     * checked under the {@link AtomicFileWriter} lock.
     */
    private volatile Wallet committedWallet;

    /**
     * This launch's wallet load, run off the main thread so onCreate meets the
     * system's start-up deadline (see DeferredWalletLoad and
     * {@link #startWalletLoad}). Inactive when the launch loads no wallet.
     * Replaced by a fresh one-shot gate for each safe-mode retry
     * ({@link #retryWalletLoadAfterSafeMode}), which loads the same way.
     */
    private volatile DeferredWalletLoad deferredWalletLoad = newDeferredWalletLoad();

    private static DeferredWalletLoad newDeferredWalletLoad() {
        return new DeferredWalletLoad(() -> Looper.myLooper() == Looper.getMainLooper());
    }

    /**
     * A safe-mode retry is loading, and who to tell when it ends. Written on
     * the main thread only; read by the status getters from any thread. A
     * waiter whose screen is destroyed is removed
     * ({@link #removeSafeModeRetryCallback}), so the list holds no dead
     * activity for the rest of the load.
     */
    private volatile boolean safeModeRetryInProgress = false;
    private final SafeModeRetryWaiters safeModeRetryCallbacks = new SafeModeRetryWaiters();

    /**
     * Screens waiting, without blocking the main thread, for this launch's own
     * wallet load (not a safe-mode retry) to end. Main thread only; completed
     * by {@link #finishDeferredWalletLoad}. See {@link WalletLoadAware}.
     */
    private final SafeModeRetryWaiters launchWalletLoadCallbacks = new SafeModeRetryWaiters();

    /**
     * The intent a screen was started with when it was sent to the loading
     * screen because the launch's wallet load had not finished (a payment
     * link, an App Connect link, a shortcut). Handed to the first
     * OnboardingActivity created after the load. Kept in memory, never in an
     * extra: OnboardingActivity is exported. Main thread only.
     */
    private Intent pendingEntryIntent;

    /** Set by the deferred worker when the parse and consistency check passed. */
    private volatile boolean deferredWalletChecked = false;
    private volatile AuthenticationGroupExtension authenticationGroupExtension;
    public static final String ACTION_WALLET_REFERENCE_CHANGED = WalletApplication.class.getPackage().getName()
            + ".wallet_reference_changed";

    public static final int VERSION_CODE_SHOW_BACKUP_REMINDER = 205;

    public static final long TIME_CREATE_APPLICATION = System.currentTimeMillis();

    public static final Logger log = LoggerFactory.getLogger(WalletApplication.class);

    private static final int BLOCKCHAIN_SYNC_JOB_ID = 1;

    public boolean myPackageReplaced = false;

    /** The wallet protobuf load threw past the internal recovery (e.g. OOM on a huge wallet). */
    private volatile boolean walletLoadFailed = false;
    private volatile boolean recoveredWalletPersistencePending = false;
    /**
     * A wipe marker is on disk that this process must not act on: an
     * unverified marker found at launch or by {@link #triggerWipe} (neither
     * loading nor deleting the wallet is safe), or any marker a Reset Wallet
     * left behind when it stopped (see {@link #recordWalletWipeStopped}).
     * Either way onboarding must not create or restore a replacement wallet
     * in this process, and {@link #fullInitialization} refuses to run.
     */
    private volatile boolean walletWipeRecoveryRequired = false;
    /** Safe mode skipped the wallet load after consecutive launch deaths (see StartupBreadcrumbs). */
    private volatile boolean walletLoadSkippedSafeMode = false;
    /** An optional startup stage failed and was skipped (catch-degrade). */
    private volatile boolean startupDegraded = false;
    /**
     * Both the primary wallet file AND the key backup are unusable — the only
     * remaining recovery is a restore from the user's recovery phrase.
     * OnboardingActivity surfaces that state explicitly.
     */
    private volatile boolean walletRecoveryFromSeedNeeded = false;

    private AutoLogout autoLogout;
    private AnrSupervisor anrSupervisor;
    /** This launch has completed (see {@link #completeLaunch}). Main thread only. */
    private boolean launchCompleted = false;

    /**
     * True from the moment the user confirms Reset Wallet until the wipe has
     * destroyed everything. While it is set the app owns no presentable
     * wallet, so the UI must show the reset in progress rather than route into
     * onboarding (the wallet file may still be there) or into the wallet
     * itself (its data is being deleted underneath it).
     */
    private final MutableStateFlow<Boolean> wipeInProgress = StateFlowKt.MutableStateFlow(false);

    @Inject
    RestartService restartService;
    @Inject
    HiltWorkerFactory workerFactory;
    @Inject
    protected AnalyticsService analyticsService;
    @Inject
    BlockchainStateDataProvider blockchainStateDataProvider;
    @Inject
    TransactionMetadataProvider transactionMetadataProvider;
    @Inject
    PlatformRepo platformRepo;
    @Inject
    IdentityRepository identityRepository;
    @Inject
    PlatformSyncService platformSyncService;
    @Inject
    TransactionMetadataSaveQueue transactionMetadataSaveQueue;
    @Inject
    de.schildbach.wallet.ui.dashpay.utils.DashPayConfig dashPayConfig;
    @Inject
    TopUpRepository topUpRepository;
    @Inject
    PackageInfoProvider packageInfoProvider;
    @Inject
    UpholdConfig upholdConfig;
    @Inject
    WalletFactory walletFactory;
    @Inject
    DashSystemService dashSystemService;
    @Inject
    WalletUIConfig walletUIConfig;
    @Inject
    SecurityInitializer securityInitializer;
    @Inject
    TxDisplayCacheService txDisplayCacheService;
    @Inject
    L1ShadowSyncService l1ShadowSyncService;
    @Inject
    de.schildbach.wallet.service.platform.sdk.SdkWalletSecretsEraser sdkWalletSecretsEraser;
    @Inject
    de.schildbach.wallet.service.platform.sdk.WalletSecretWriteFence walletSecretWriteFence;
    @Inject
    CutoverCoordinator cutoverCoordinator;
    @Inject
    CutoverEvidenceCollector cutoverEvidenceCollector;
    @Inject
    de.schildbach.wallet.service.platform.sdk.CutoverUiDataService cutoverUiDataService;
    @Inject
    SwapTrackingService swapTrackingService;
    @Inject
    de.schildbach.wallet.service.platform.sdk.SeamOutputLockRegistry seamOutputLockRegistry;
    // Lazy: only reset on Reset Wallet; never constructed at startup for that.
    @Inject
    dagger.Lazy<de.schildbach.wallet.service.platform.sdk.CoinJoinFundsMigrationService> coinJoinFundsMigrationService;
    @Inject
    dagger.Lazy<de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService> shieldedBalanceService;
    // The payment paths' wipe barrier: raised when Reset Wallet starts, lowered once the old wallet is gone.
    @Inject
    public de.schildbach.wallet.payments.FundingSelectionLock fundingSelectionLock;
    @Inject
    de.schildbach.wallet.ui.more.connections.DashConnectConfig dashConnectConfig;
    private WalletBalanceObserver walletBalanceObserver;
    @Inject
    public ExchangeIntegrationProvider exchangeIntegrationProvider;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        instance = this;
    }

    public boolean walletFileExists() {
        return walletFile.exists();
    }

    /**
     * Startup has two durable wallet sources: the primary protobuf and the
     * transaction-stripped key backup. The public {@link #walletFileExists()}
     * predicate intentionally keeps its old, strict meaning because onboarding
     * uses it to distinguish an already-loaded primary wallet from first run.
     */
    private boolean recoverableWalletFileExists() {
        return walletFileExists() || getFileStreamPath(Constants.Files.WALLET_KEY_BACKUP_PROTOBUF).exists();
    }

    /**
     * True when loading was unsuccessful, skipped, a recovered wallet could
     * not be persisted, or a wipe marker is unverified or left by a stopped
     * Reset Wallet. OnboardingActivity must show
     * the crash-report path instead of onboarding/`wallet!!` routing.
     */
    public boolean isWalletLoadDegraded() {
        // During a safe-mode retry the answer is already known — still
        // degraded until the retry reports back — and the caller is the
        // recovery UI on the main thread, which must not wait for the parse.
        if (!safeModeRetryInProgress) {
            awaitDeferredWalletLoad();
        }
        return walletLoadFailed || walletLoadSkippedSafeMode || recoveredWalletPersistencePending
                || walletWipeRecoveryRequired;
    }

    /** @see #walletWipeRecoveryRequired */
    public boolean isWalletWipeRecoveryRequired() {
        return walletWipeRecoveryRequired;
    }

    /**
     * Whether a wallet created or restored now must be refused because a wipe
     * marker is on disk. The next cold launch would treat a valid marker as
     * an unfinished Reset Wallet and destroy the replacement, and an
     * unverified one forbids touching the wallet files at all. Re-reads the
     * marker rather than trusting {@link #walletWipeRecoveryRequired} alone,
     * and latches that flag when it finds one, so the degraded screen takes
     * over from here on.
     */
    public boolean isWalletReplacementRefused() {
        if (walletWipeRecoveryRequired) {
            return true;
        }
        if (WalletWipeState.INSTANCE.inspect(getFilesDir(), getNoBackupFilesDir()) != WalletWipeState.State.NONE) {
            walletWipeRecoveryRequired = true;
            return true;
        }
        return false;
    }

    /** Whether safe mode (crash-loop breaker) skipped the wallet load this launch. */
    public boolean isSafeModeLaunch() {
        return walletLoadSkippedSafeMode;
    }

    /**
     * A safe-mode retry ({@link #retryWalletLoadAfterSafeMode}) is loading the
     * wallet right now, so {@link #getWallet()} would wait for its parse.
     * Never waits; any thread.
     */
    public boolean isSafeModeRetryInProgress() {
        return safeModeRetryInProgress;
    }

    /**
     * Whether {@code activity} waits on the main thread, before it is created,
     * for the wallet load in progress: not during a safe-mode retry, and never
     * for a {@link WalletLoadAware} screen. See onActivityPreCreated in onCreate.
     */
    @VisibleForTesting
    static boolean awaitsWalletLoadBeforeCreate(final Activity activity, final boolean safeModeRetryInProgress) {
        return !safeModeRetryInProgress && !(activity instanceof WalletLoadAware);
    }

    /**
     * This launch's own wallet load (not a safe-mode retry) has not finished:
     * reading the wallet now would wait on the calling thread for the parse.
     * Never waits; any thread. Screens that are {@link WalletLoadAware} check
     * it before anything that reads the wallet.
     */
    public boolean isLaunchWalletLoadInProgress() {
        return !safeModeRetryInProgress && deferredWalletLoad.isInProgress();
    }

    /**
     * Main thread: call {@code onDone} on the main thread once this launch's
     * wallet load has finished, either way (true when a usable wallet is
     * loaded). Returns false, and never calls it, when no launch load is in
     * progress: the caller goes on at once. A caller that goes away first
     * removes it with {@link #removeLaunchWalletLoadCallback}.
     */
    @MainThread
    public boolean whenLaunchWalletLoadFinishes(@NonNull final Consumer<Boolean> onDone) {
        if (!isLaunchWalletLoadInProgress()) {
            return false;
        }
        launchWalletLoadCallbacks.add(onDone);
        return true;
    }

    /** Main thread: {@code onDone} no longer wants the answer (its screen was destroyed). */
    @MainThread
    public void removeLaunchWalletLoadCallback(@NonNull final Consumer<Boolean> onDone) {
        launchWalletLoadCallbacks.remove(onDone);
    }

    /**
     * Main thread: remember the intent a screen was started with while the
     * launch's wallet load was running, for the first OnboardingActivity after
     * the load (see {@link #pendingEntryIntent}). A later one replaces it.
     */
    @MainThread
    public void setPendingEntryIntent(@Nullable final Intent intent) {
        pendingEntryIntent = intent;
    }

    /** Main thread: the pending entry intent, left in place; null when there is none. */
    @MainThread
    @Nullable
    public Intent peekPendingEntryIntent() {
        return pendingEntryIntent;
    }

    /**
     * Main thread: drop the pending entry intent if it is still {@code intent}
     * (the same instance): its loading screen was closed. A later one that
     * replaced it is kept.
     */
    @MainThread
    public void discardPendingEntryIntent(@NonNull final Intent intent) {
        if (pendingEntryIntent == intent) {
            pendingEntryIntent = null;
        }
    }

    /** Main thread: the pending entry intent, once; null when there is none. */
    @MainThread
    @Nullable
    public Intent takePendingEntryIntent() {
        final Intent intent = pendingEntryIntent;
        pendingEntryIntent = null;
        return intent;
    }

    /**
     * Both the primary wallet AND the key backup are unusable — only a restore
     * from the recovery phrase can bring this wallet back.
     */
    public boolean isWalletRecoveryFromSeedNeeded() {
        if (!safeModeRetryInProgress) { // see isWalletLoadDegraded
            awaitDeferredWalletLoad();
        }
        return walletRecoveryFromSeedNeeded;
    }

    /**
     * Preserve any existing (unusable) wallet file aside before a
     * restore-from-seed writes a fresh one at the same path — the degraded
     * recovery flow calls this so NOTHING is ever overwritten. Safe to call
     * when the file no longer exists (the oversize guard may already have
     * renamed it).
     */
    public void preserveWalletFileForRecovery() {
        if (walletFile != null && walletFile.exists()) {
            WalletFileSizeGuard.preserveAside(walletFile, "pre-seed-restore");
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // CRASH-TRACE HANDLING FIRST — before the wallet load, the SDK engines,
        // logging, Firebase, everything that can die on a large wallet. Any
        // launch crash from here on is persisted to cache/crash.trace and the
        // NEXT launch offers the report dialog even with no adb and no
        // Crashlytics (the app itself is the diagnostic channel).
        CrashReporter.init(getCacheDir());
        // Numbered, PERSISTED launch-stage markers. Also decides whether this
        // launch runs in SAFE MODE (two consecutive launches died before the
        // main UI → skip the wallet load + engine starts so the app opens and
        // offers the crash report — see StartupBreadcrumbs). The system's
        // record of how the previous process ended decides whether a launch
        // that died early was a crash at all: a background start the system
        // killed for missing its start-up deadline, or a low-memory kill, is
        // not (one binder call, no logging, null below API 30).
        StartupBreadcrumbs.init(getFilesDir(), ProcessExitReasons.previousExitOrNull(this));

        runStartupStage(StartupBreadcrumbs.STAGE_LOGGING_INITIALIZED, "LOGGING_INITIALIZED", this::initLogging);
        // WHY THE PREVIOUS PROCESS DIED (LMK / ANR / crash / user) — asked of the
        // system as soon as the log file appender exists, answered on a daemon
        // thread. A reaped process leaves NOTHING in its own log; this is the only
        // record of it that reaches the support report.
        ProcessExitReasons.logRecentExits(this);
        runStartupStage(StartupBreadcrumbs.STAGE_FIREBASE_INITIALIZED, "FIREBASE_INITIALIZED", () -> {
            FirebaseApp.initializeApp(this);
            if (FirebaseApp.getApps(this).isEmpty()) {
                // Built without google-services.json (the Firebase config is intentionally optional,
                // see gradle/google-services.gradle). Initialize a placeholder app so DI-provided
                // Firebase services (auth, analytics) can be constructed; their network calls fail
                // soft inside existing error handling instead of crashing the process.
                log.warn("no Firebase config in this build; initializing placeholder FirebaseApp");
                FirebaseApp.initializeApp(this, new com.google.firebase.FirebaseOptions.Builder()
                        .setApplicationId("1:000000000000:android:0000000000000000000000")
                        .setProjectId(AnalyticsService.PLACEHOLDER_FIREBASE_PROJECT_ID)
                        // must match Firebase's AIza[0-9A-Za-z\-_]{35} API-key format check
                        .setApiKey("AIzaSyPlaceholderLocalBuild000000000000")
                        .build());
            }
        });
        // Apply the user's analytics choice (Settings, MO-1065) to the Firebase SDK now that
        // FirebaseApp exists, so its automatic events (session_start, screen_view, ...) follow
        // it even on a launch that never logs an event of ours.
        runStartupStage(-1, "ANALYTICS_PREFERENCE", analyticsService::applyStoredSetting);
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true);
        log.info("STARTUP WalletApplication.onCreate()");
        config = new Configuration(PreferenceManager.getDefaultSharedPreferences(this));
        // After process death Android restores the top activity directly, skipping the
        // normal onboarding entry points that call init() — do it here so OnboardingState
        // is usable on every startup path
        OnboardingState.INSTANCE.init(config);
        new Thread(this::initializeAppsFlyer).start();
        autoLogout = new AutoLogout(config);
        autoLogout.registerDeviceInteractiveReceiver(this);
        registerActivityLifecycleCallbacks(new WalletActivityTracker(this, config, autoLogout, restartService));
        // WHICH THREAD burns CPU while the app is in the background (QA saw
        // EXCESSIVE_RESOURCE_USAGE kills of the cached process with an empty
        // log). Non-prod only; samples /proc every minute while no activity
        // is visible, never keeps the process alive. See ThreadCpuSampler.
        // Started once the tracker that feeds AppForegroundMonitor is
        // registered; the sampler itself waits an interval before its first
        // scan, since the monitor reads "background" until an activity starts.
        ThreadCpuSampler.start();
        // The launch's deferred wallet load must be finished before
        // ANY activity is created (review, 2026-09-30). UI lifecycle code reads
        // the wallet synchronously (fragments' onAttach, view models); blocked
        // there with a window already showing, a mid-load open could take an
        // input-dispatch ANR. Waiting in onActivityPreCreated happens before
        // the activity has a window, which is exactly where the old
        // synchronous load made the user wait, and only for what is left of
        // the load. A no-op when no deferred load is running.
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityPreCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                // Not during a safe-mode retry: the recovery screen is already
                // up and must stay responsive (a rotation recreates it). It
                // reads only the nonblocking status getters; a real wallet
                // reader still waits in the gate.
                //
                // Not for a WalletLoadAware screen either: it checks
                // isLaunchWalletLoadInProgress before reading the wallet and,
                // while the load runs, waits for it without blocking the main
                // thread (or hands over to the loading screen that does). A
                // main thread blocked here for the seconds a large wallet takes
                // to parse is an input-dispatch ANR as soon as the user presses
                // Back. Every other screen still waits here.
                if (awaitsWalletLoadBeforeCreate(activity, safeModeRetryInProgress)) {
                    awaitDeferredWalletLoad();
                }
            }
            @Override public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) { }
            @Override public void onActivityStarted(@NonNull Activity activity) { }
            @Override public void onActivityResumed(@NonNull Activity activity) { }
            @Override public void onActivityPaused(@NonNull Activity activity) { }
            @Override public void onActivityStopped(@NonNull Activity activity) { }
            @Override public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) { }
            @Override public void onActivityDestroyed(@NonNull Activity activity) { }
        });
        walletFile = getFileStreamPath(Constants.Files.WALLET_FILENAME_PROTOBUF);
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_CONFIG_LOADED, "CONFIG_LOADED");
        routeWalletLoad(runnable -> new Thread(runnable, "wallet-load").start());

        // enable deadlock warnings to try to catch the cause of the stuck at "Syncing 31%"
        Threading.setUseDefaultAndroidPolicy(false);
        Threading.warnOnLockCycles();

        Threading.uncaughtExceptionHandler = (thread, throwable) -> {
            log.info("dashj uncaught exception", throwable);
            CrashReporter.saveBackgroundTrace(throwable, packageInfoProvider.getPackageInfo());
        };

        try {
            syncExploreData();
        } catch (Exception ex) {
            log.error(ex.getMessage(), ex);
            CrashReporter.saveBackgroundTrace(ex, packageInfoProvider.getPackageInfo());
        }

        resetBlockchainSyncProgress();

        runStartupStage(-1, "DEBUG_RECEIVERS", () -> {
            // DEBUG-only adb trigger for an L1 shadow hard reset; provably a
            // no-op in release builds (the method returns before registering).
            L1ShadowDebugReset.registerIfDebug(this, l1ShadowSyncService);
            // DEBUG-only adb trigger for a one-shot Phase 5d cutover readiness
            // readout (advisory only — can never commit a cutover).
            CutoverDebugReadout.registerIfDebug(this, cutoverCoordinator, cutoverEvidenceCollector);
        });

        // resume status polling for any DEX swaps still in flight
        runStartupStage(-1, "SWAP_TRACKING", swapTrackingService::start);

        // enable TLS 1.3 support on Android 9 and lower
        // Android 10 and above support TLS 1.3 by default
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1);
        }

        // THE LAUNCH-COMPLETE MILESTONE. Everything that can crash-loop the app
        // is behind us, so this launch counts as a SUCCESS right now and the
        // crash-loop strike counter is cleared here — NOT inferred later from a
        // survival timer. A process death after this point (lowmemorykiller
        // reclaiming a backgrounded app, a swipe-away, a reboot) is not a launch
        // failure and must never latch safe mode.
        //
        // A launch that is loading the wallet completes instead from
        // finishDeferredWalletLoad, once the load has actually finished.
        if (!deferredWalletLoad.isInProgress()) {
            completeLaunch();
        }
    }

    /**
     * The launch succeeded: start the ANR watchdog, then write the
     * launch-complete milestone. Main thread, after onCreate has run to its
     * end (directly from its last line, or posted by
     * {@link #finishDeferredWalletLoad}). Both can happen for one launch (a
     * worker that could not start completes inline during onCreate); only the
     * first runs, because AnrSupervisor.start() queues its runnable again
     * until the first one has begun.
     *
     * The watchdog starts only now, not earlier in onCreate: the first
     * activity's deliberate wait for the wallet load in onActivityPreCreated
     * would otherwise time out its one-second main-looper probe and be
     * reported as an ANR. 12.0.2, which loaded synchronously in onCreate,
     * also started it after the load.
     */
    @VisibleForTesting
    @MainThread
    void completeLaunch() {
        if (launchCompleted) {
            return;
        }
        launchCompleted = true;
        try {
            if (anrSupervisor == null) {
                anrSupervisor = new AnrSupervisor();
            }
            anrSupervisor.start();
        } catch (final Throwable t) {
            // Optional diagnostics: a watchdog that cannot start (no native
            // thread left) must not fail the launch.
            log.error("ANR watchdog could not start", t);
            try {
                CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
            } catch (final Throwable ignored) {
            }
        }
        StartupBreadcrumbs.markLaunchComplete();
    }

    /**
     * Decide this launch's wallet load and start it: none under a wipe marker
     * (blocked, or the interrupted wipe is finished instead), none in safe
     * mode, otherwise {@link #startWalletLoad} on {@code worker}. No start
     * kind takes a synchronous path: the user's own launches load off the
     * main thread too (12.0.2 report, 2026-11-28).
     */
    @VisibleForTesting
    @MainThread
    void routeWalletLoad(final Executor worker) {
        WalletWipeState.State wipeState = WalletWipeState.INSTANCE.inspect(getFilesDir(), getNoBackupFilesDir());
        if (wipeState == WalletWipeState.State.RECOVERY_REQUIRED) {
            walletWipeRecoveryRequired = true;
            log.warn("unverified wallet reset state; preserving files and blocking wallet startup");
        } else if (wipeState == WalletWipeState.State.PENDING) {
            // The previous process died inside a Reset Wallet. What is left on
            // disk is a half-destroyed wallet, and loading it would present it
            // as the user's own. Finish the wipe instead — it is idempotent,
            // and it is the only path to a state the user can act on.
            WalletApplicationExt.INSTANCE.resumeInterruptedWipe(this);
        } else if (recoverableWalletFileExists()) {
            if (StartupBreadcrumbs.isSafeModeAdvised()) {
                // Crash-loop breaker: the last two launches died before the
                // main UI. Skip the wallet load and every engine start so the
                // app OPENS and OnboardingActivity offers the crash report;
                // the launch after this one retries a normal start.
                walletLoadSkippedSafeMode = true;
                log.warn("SAFE MODE: {} consecutive launches died before the main UI — "
                        + "skipping the wallet load so the app can open and offer a crash report",
                        StartupBreadcrumbs.SAFE_MODE_THRESHOLD);
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_SKIPPED_SAFE_MODE,
                        "WALLET_LOAD_SKIPPED_SAFE_MODE");
            } else {
                startWalletLoad(worker);
            }
        }
    }

    /**
     * Start this launch's wallet load: the parse and the consistency check on
     * {@code worker}, so onCreate returns inside the system's start-up
     * deadline. The main-thread half (publish, finalizeInitialization, the
     * launch-complete milestone) follows in {@link #finishDeferredWalletLoad};
     * anything that asks for the wallet meanwhile waits in the gate.
     *
     * <p>Every start loads this way, the user's own launches included. A
     * 61.6 MB wallet took 6-9 s to parse and 2-5 s to check on the main
     * thread of a launcher start, and two such launches in a row were killed
     * ("[BIND APPLICATION ANR] … failed to complete startup", importance
     * FOREGROUND), which put the next launch in safe mode (12.0.2 report,
     * 2026-11-28). The first activity still waits for the load in
     * onActivityPreCreated, where no start-up deadline applies.
     *
     * <p>A failure to start the load opens the app degraded, as a failed
     * parse does, and never leaves a gate that no worker will release.
     */
    @VisibleForTesting
    @MainThread
    void startWalletLoad(final Executor worker) {
        // Diagnostic only: every start loads off the main thread.
        logStartKind();
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_BEGIN, "WALLET_LOAD_BEGIN",
                "size=" + walletFile.length());
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_DEFERRED, "WALLET_LOAD_DEFERRED");
        log.info("loading the wallet off the main thread");
        try {
            initEnvironment();
            final Handler mainHandler = new Handler(Looper.getMainLooper());
            deferredWalletLoad.start(
                    this::runDeferredWalletLoad,
                    this::finishDeferredWalletLoad,
                    mainHandler::post,
                    worker);
        } catch (final Throwable t) {
            // DO NOT crash the launch and DO NOT touch the wallet file — open
            // degraded so OnboardingActivity can offer the crash report.
            recordWalletLoadStartFailure(t, "wallet load could not start — opening degraded for crash reporting");
            // If the gate opened but its worker never ran, end it here (main
            // thread, which is where it ends); start() released the parse wait.
            deferredWalletLoad.runCompletion();
        }
    }

    /** A wallet load that never reached its worker: degraded, recorded for the crash report. Main thread. */
    private void recordWalletLoadStartFailure(final Throwable t, final String message) {
        walletLoadFailed = true;
        log.error(message, t);
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_FAILED,
                "WALLET_LOAD_FAILED", t.getClass().getName());
        try {
            CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
        } catch (final Throwable ignored) {
        }
    }

    /**
     * The worker half of a launch's wallet load: the parse and the consistency
     * check. Failures open the app degraded, with the wallet file untouched.
     */
    private void runDeferredWalletLoad() {
        try {
            org.bitcoinj.core.Context.propagate(Constants.CONTEXT);
            deferredWalletChecked = loadAndCheckWallet();
        } catch (final Throwable t) {
            walletLoadFailed = true;
            log.error("deferred wallet load FAILED — opening degraded for crash reporting", t);
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_FAILED,
                    "WALLET_LOAD_FAILED", t.getClass().getName() + ": " + t.getMessage());
            try {
                CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
            } catch (final Throwable ignored) {
            }
        }
    }

    /**
     * The main-thread half: publish the wallet and finish initialisation right
     * after the check, then mark the milestone.
     * Runs once, posted by the worker or inline from the gate.
     */
    private void finishDeferredWalletLoad() {
        if (deferredWalletChecked && wallet != null) {
            try {
                publishLoadedWallet();
            } catch (final Throwable t) {
                walletLoadFailed = true;
                log.error("deferred wallet load: finishing initialisation FAILED — opening degraded", t);
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_FAILED,
                        "WALLET_LOAD_FAILED", t.getClass().getName() + ": " + t.getMessage());
                try {
                    CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
                } catch (final Throwable ignored) {
                }
            }
        }
        log.info("deferred wallet load finished (loaded={}, safeModeRetry={})",
                wallet != null && !walletLoadFailed, safeModeRetryInProgress);
        // A safe-mode retry runs long after this launch was declared complete;
        // only the launch's own deferred load still owes the milestone.
        //
        // Posted, never run here: this completion can run inline during
        // onCreate (a worker that could not start, or a main-thread reader
        // there), and the launch is a success only once onCreate has returned.
        // A post made during onCreate runs after it; in the inline case the
        // end of onCreate also completes the launch, and completeLaunch runs
        // only the first of the two.
        if (!safeModeRetryInProgress) {
            new Handler(Looper.getMainLooper()).post(this::completeLaunch);
            // The screens waiting for this load go on: the gate is complete
            // only after this completion returns, so they are told on the
            // next main-thread message, when isLaunchWalletLoadInProgress()
            // already answers false.
            final boolean loaded = wallet != null && !walletLoadFailed;
            new Handler(Looper.getMainLooper()).post(() -> launchWalletLoadCallbacks.complete(loaded));
        }
    }

    /** Log who started this process (the user, or background work). */
    private void logStartKind() {
        log.info("STARTUP start kind: {}", DeferredWalletLoad.describeStart(this));
    }

    /**
     * A reader's wait for the launch's wallet load, if one is running
     * (see DeferredWalletLoad): always past the parse and check, so the field
     * is never null-because-loading or provisional; the main-thread completion
     * after that only up to the gate's bound.
     */
    private void awaitDeferredWalletLoad() {
        deferredWalletLoad.awaitForCaller();
    }

    /**
     * The same wait for a caller that replaces, destroys, writes or persists
     * the wallet (setWallet, resetBlockchain, the wipe steps, saveWallet,
     * backupWallet, processDirectTransaction): never bounded, so it cannot run
     * against an unfinished load or race the worker's assignment of the
     * wallet it is loading. Pure readers keep the bound on the main-thread
     * completion, which is the deadlock guard for a reader holding the dashj
     * wallet lock.
     */
    private void awaitDeferredWalletLoadForMutation() {
        deferredWalletLoad.awaitForCaller(true);
    }

    /**
     * For a background component that changes the wallet it got from
     * {@link #getWallet()} (BootstrapReceiver's upgrade and maintenance on
     * MY_PACKAGE_REPLACED): wait until the launch's wallet load has finished
     * completely, main-thread initialisation included. A no-op otherwise.
     */
    @WorkerThread
    public void awaitWalletReadyForMutation() {
        awaitDeferredWalletLoadForMutation();
    }

    /**
     * SAFE-MODE ESCAPE HATCH — retry the wallet load that safe mode skipped,
     * in this same process, at the user's request (or automatically when the
     * degraded screen is re-entered on a warm start).
     *
     * This exists because the safe-mode verdict is taken ONCE, in
     * {@link #onCreate()}. Re-opening the app while the safe-mode process is
     * still alive does not re-run onCreate, so without this the user saw the
     * degraded screen on every open until the process happened to die — which
     * is exactly what a QA device hit. NOTHING is wiped: this is the same load
     * a normal launch performs.
     *
     * OFF THE MAIN THREAD (2026-10-01, Joel's build-22 logs): the retry ran
     * fullInitialization() inline from the button's click handler, so a large
     * wallet's 5-13 s parse blocked the main thread and both of his retries
     * died of "Input dispatching timed out". It now loads the way a
     * normal launch does: the parse and check on a worker behind a fresh
     * {@link DeferredWalletLoad} gate, the publish and initialisation posted
     * back to the main thread.
     *
     * Main thread only. {@code onDone} runs on the main thread, with true
     * when the wallet is loaded and normal routing may proceed; a call made
     * while a retry is already loading is answered when that one finishes.
     * A caller that goes away first removes it with
     * {@link #removeSafeModeRetryCallback}.
     */
    @MainThread
    public void retryWalletLoadAfterSafeMode(@NonNull final Consumer<Boolean> onDone) {
        if (walletWipeRecoveryRequired) {
            // fullInitialization() would refuse anyway; keep the safe-mode
            // verdict and the breadcrumbs as they are, and start no load.
            // Answered at once, on the main thread like every answer.
            log.warn("SAFE MODE ESCAPE refused: a wipe marker blocks loading the wallet");
            onDone.accept(false);
            return;
        }
        if (safeModeRetryInProgress) {
            safeModeRetryCallbacks.add(onDone);
            return;
        }
        if (!walletLoadSkippedSafeMode) {
            onDone.accept(wallet != null && !isWalletLoadDegraded());
            return;
        }
        log.warn("SAFE MODE ESCAPE: retrying the skipped wallet load in-process, off the main thread");
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_SAFE_MODE_RETRY, "SAFE_MODE_RETRY");
        // walletLoadSkippedSafeMode stays set until the load is over, so a
        // recovery screen recreated meanwhile still routes as safe mode and
        // joins this retry instead of reaching a blocking wallet read.
        safeModeRetryInProgress = true;
        safeModeRetryCallbacks.add(onDone);
        try {
            initEnvironmentIfNeeded();
        } catch (final Throwable t) {
            // Same handling as a failed load: stay degraded for crash
            // reporting, never crash and never touch the wallet file.
            walletLoadFailed = true;
            log.error("safe-mode retry FAILED before the load — staying degraded", t);
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_FAILED,
                    "WALLET_LOAD_FAILED", t.getClass().getName() + ": " + t.getMessage());
            try {
                CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
            } catch (final Throwable ignored) {
            }
            walletLoadSkippedSafeMode = false;
            completeSafeModeRetry();
            return;
        }
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final DeferredWalletLoad load = newDeferredWalletLoad();
        deferredWalletLoad = load;
        try {
            load.start(
                    this::runDeferredWalletLoad,
                    () -> {
                        // The load is over (either way): this is no longer a
                        // launch that skipped it. Cleared before the publish so
                        // initialisation runs as for any loaded wallet.
                        walletLoadSkippedSafeMode = false;
                        finishDeferredWalletLoad();
                        completeSafeModeRetry();
                    },
                    mainHandler::post,
                    runnable -> new Thread(runnable, "wallet-load-retry").start());
        } catch (final Throwable t) {
            // The worker never started (start() has released any reader
            // waiting for the parse). Stay degraded, as a failed load does,
            // and end the gate here: the completion tells every waiter.
            recordWalletLoadStartFailure(t, "safe-mode retry could not start the wallet load — staying degraded");
            load.runCompletion();
        }
    }

    /** Main thread: the retry's load is over, either way; tell every waiter. */
    private void completeSafeModeRetry() {
        // A recovered wallet whose primary save failed is loaded but not
        // usable: it stays degraded. safeModeRetryInProgress is still set
        // here, so isWalletLoadDegraded() answers without waiting.
        final boolean loaded = wallet != null && !isWalletLoadDegraded();
        if (loaded) {
            // The load works: the strikes that engaged safe mode were a false
            // alarm (a killed background process, not a failing launch). Clear
            // the latch on disk so no later launch engages off that history.
            StartupBreadcrumbs.clearSafeModeLatch();
        } else {
            log.warn("safe-mode retry FAILED — staying degraded");
        }
        safeModeRetryInProgress = false;
        safeModeRetryCallbacks.complete(loaded);
        if (loaded) {
            // The balance widget skipped its updates while the retry loaded
            // (see WalletBalanceWidgetProvider.walletNotReady), and nothing
            // else refreshes it until the blockchain service starts, which
            // can wait for the user to return to the app. Runs after the flag
            // is cleared, or the widget would still read "not ready". This
            // runs inside the load's own main-thread completion, after the
            // parse, so the balance read does not wait.
            try {
                WalletBalanceWidgetProvider.updateWidgets(this, getWalletBalance());
            } catch (final Throwable t) {
                log.warn("could not refresh the balance widget after the safe-mode retry", t);
            }
        }
    }

    /**
     * Main thread: {@code onDone}, passed to {@link #retryWalletLoadAfterSafeMode},
     * no longer wants the answer (its screen was destroyed, e.g. by a rotation
     * during a multi-minute parse). It will not be called, and the application
     * stops holding it. The retry itself keeps loading; a recreated screen
     * joins it with a new callback.
     */
    @MainThread
    public void removeSafeModeRetryCallback(@NonNull final Consumer<Boolean> onDone) {
        safeModeRetryCallbacks.remove(onDone);
    }

    /**
     * Catch-degrade wrapper for OPTIONAL launch stages: a failure logs, records
     * a non-fatal trace (rides along in the support report) and sets the
     * degraded latch — the app still OPENS. Never used for the wallet load
     * itself, which has its own dedicated failure handling.
     */
    private void runStartupStage(final int breadcrumbStage, final String name, final Runnable stage) {
        try {
            stage.run();
            if (breadcrumbStage >= 0) {
                StartupBreadcrumbs.mark(breadcrumbStage, name);
            }
        } catch (final Throwable t) {
            startupDegraded = true;
            log.error("startup stage {} FAILED — continuing degraded", name, t);
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_DEGRADED, "DEGRADED:" + name,
                    t.getClass().getName() + ": " + t.getMessage());
            try {
                CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
            } catch (final Throwable ignored) {
            }
        }
    }

    // Initialize AppsFlyer
    private void initializeAppsFlyer() {
        try {
            AppsFlyerLib appsFlyerLib = AppsFlyerLib.getInstance();
            appsFlyerLib.init(BuildConfig.APPSFLYER_ID, null, this);
            appsFlyerLib.setAppInviteOneLink(BuildConfig.APPSFLYER_TEMPLATE_ID);
            appsFlyerLib.setDebugLog(BuildConfig.DEBUG);
            appsFlyerLib.setLogLevel(com.appsflyer.AFLogger.LogLevel.VERBOSE);
            String customerId = config.getUniqueId();
            appsFlyerLib.setCustomerUserId(customerId);
            appsFlyerLib.start(this);

            // Register conversion listener after successful initialization
            appsFlyerLib.registerConversionListener(this, new com.appsflyer.AppsFlyerConversionListener() {
                @Override
                public void onConversionDataSuccess(Map<String, Object> data) {
                    log.info("AppsFlyer conversion received: {}", data);
                    if (data != null) {
                        log.info("Available keys: {}", data.keySet());
                        handleDeepLinkData(data);
                    }
                }

                @Override
                public void onConversionDataFail(String error) {
                    log.error("AppsFlyer conversion failed: {}", error);
                }

                @Override
                public void onAppOpenAttribution(Map<String, String> data) {
                    log.info("AppsFlyer app open attribution: {}", data);
                    if (data != null) {
                        log.info("Available attribution keys: {}", data.keySet());
                        Map<String, Object> objectData = new HashMap<>(data);
                        handleDeepLinkData(objectData);
                    }
                }

                @Override
                public void onAttributionFailure(String error) {
                    log.error("AppsFlyer attribution failure: {}", error);
                }

                private void handleDeepLinkData(Map<String, Object> data) {
                    String deepLinkValue = extractDeepLink(data);
                    if (deepLinkValue != null) {
                        log.info("Processing deep link: {}", deepLinkValue);
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                                Intent intent = new Intent(getApplicationContext(), de.schildbach.wallet.ui.InviteHandlerActivity.class);
                                intent.setData(Uri.parse(deepLinkValue));
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(intent);
                            });
                    } else {
                        log.warn("No deep link found in AppsFlyer data");
                    }
                }

                private String extractDeepLink(Map<String, Object> data) {
                    // Define keys in order of preference
                    String[] possibleKeys = {"af_dp", "deep_link_value", "link", "af_sub1"};
                    for (String key : possibleKeys) {
                        Object value = data.get(key);
                        if (value instanceof String) {
                            String stringValue = (String) value;
                            if (!stringValue.trim().isEmpty()) {
                                log.info("Found deep link in key '{}': {}", key, stringValue);
                                return stringValue;
                            }
                        }
                    }
                    return null;
                }
            });
        } catch (Exception e) {
            log.warn("Failed to initialize AppsFlyer: {}", e.getMessage());
        }
    }

    @Override
    public void onTerminate() {
        super.onTerminate();
        walletBalanceObserver.close();
        topUpRepository.close();
        // Null when the launch never completed (completeLaunch starts it).
        if (anrSupervisor != null) {
            anrSupervisor.stop();
        }
    }

    private void syncExploreData() {
        boolean isMainNet = Constants.NETWORK_PARAMETERS.getId().equals(NetworkParameters.ID_MAINNET);
        ExploreSyncWorker.Companion.run(getApplicationContext(), isMainNet);
    }

    public void fullInitialization() {
        if (walletWipeRecoveryRequired) {
            return;
        }
        long t0 = System.currentTimeMillis();
        initEnvironment();
        log.info("STARTUP fullInit: initEnvironment done in {}ms", System.currentTimeMillis() - t0);
        long t1 = System.currentTimeMillis();
        loadWalletFromProtobuf();
        log.info("STARTUP fullInit: loadWalletFromProtobuf done in {}ms", System.currentTimeMillis() - t1);
        log.info("STARTUP fullInit: total {}ms", System.currentTimeMillis() - t0);
    }

    public void initEnvironmentIfNeeded() {
        if (!basicWalletInitializationFinished) {
            initEnvironment();
        }
    }

    private void initEnvironment() {
        basicWalletInitializationFinished = true;

        new LinuxSecureRandom(); // init proper random number generator

        if (!Constants.IS_PROD_BUILD) {
            StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder().detectAll().permitDiskReads()
                    .permitDiskWrites().penaltyLog().build());
        }

        Threading.throwOnLockCycles();
        // TODO: do we need this commented out for saving
        // org.bitcoinj.core.Context.enableStrictMode();
        org.bitcoinj.core.Context.propagate(Constants.CONTEXT);

        // Pre-warm RegTestParams on this single-threaded startup path.
        //
        // dashj's ZeroConfCoinSelector.isTransactionSelectable() compares a pending tx's params
        // against RegTestParams.get() for *every* pending output it considers. This selector is
        // used by getAnonymizableBalance(), send flows and ByAddressCoinSelector. RegTestParams.get()
        // lazily runs the RegTestParams constructor, which recomputes the regtest genesis X11 hash
        // and checkState()s it against a hardcoded value. When that lazy construction first happens
        // on a contended background thread (notably CoinJoin's IO coroutines, which do heavy
        // concurrent X11 hashing) a transient bad X11 result makes the checkState throw and crashes
        // balance calculation - even though this wallet never runs on regtest.
        //
        // Forcing the (synchronized, cached) construction here, before any concurrent hashing
        // begins, makes the instance compute correctly once and be reused forever, closing the race.
        try {
            RegTestParams.get();
        } catch (Throwable t) {
            log.warn("failed to pre-warm RegTestParams", t);
        }

        log.info("=== starting app using configuration: {}, {}", BuildConfig.FLAVOR,
                Constants.NETWORK_PARAMETERS.getId());

        MnemonicCodeExt.initMnemonicCode(this);

        activityManager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);

        blockchainServiceIntent = new Intent(this, BlockchainServiceImpl.class);
    }

    /**
     * Only used by onboarding after creating or restoring a wallet, so it is
     * the one point every replacement wallet passes before anything is
     * persisted: {@link #saveWalletAndFinalizeInitialization} saves whatever
     * this installed.
     *
     * @return false, with nothing changed, when {@link #isWalletReplacementRefused}
     *   says a wipe marker forbids a replacement. Callers must stop their flow
     *   and send the user back to the degraded screen.
     */
    /** Outcome of {@link #installWallet}. */
    public enum WalletInstallResult {
        INSTALLED,
        /** {@link #isWalletReplacementRefused}: a wipe marker forbids a replacement. */
        REFUSED,
        /** A saved wallet is installed and the caller may not replace it. */
        ALREADY_INSTALLED
    }

    /**
     * Serializes every wallet install with every primary save: the
     * check-then-install in {@link #installWallet}, {@link #saveWallet} and
     * the setup save in {@link #saveWalletAndFinalizeInitialization} hold it,
     * so no install can pass the "no saved wallet" check while another
     * flow's wallet becomes the saved one. Never held while waiting for the
     * deferred wallet load.
     */
    private final Object walletInstallLock = new Object();

    /**
     * Whether a wallet is installed and saved, with no reset tearing it down
     * (see {@code OnboardingActivityKt.onboardingScreenIsStale}). An
     * onboarding create or restore must not install over it.
     */
    public boolean hasInstalledWallet() {
        return OnboardingActivityKt.onboardingScreenIsStale(walletFileExists(), hasWallet(), isWipeInProgress());
    }

    /**
     * Installs a created or restored wallet. The check and the install are
     * one step under {@link #walletInstallLock}: two onboarding screens that
     * finish at once cannot both pass the check, and neither can install
     * over a wallet another screen has just saved.
     *
     * @param replaceInstalled true only for forgot-PIN recovery, which
     *   replaces the installed wallet on purpose. Onboarding passes false.
     */
    @NonNull
    public WalletInstallResult installWallet(Wallet newWallet, boolean replaceInstalled)
            throws GeneralSecurityException, IOException {
        // Outside the lock: the deferred load must never wait on it.
        awaitDeferredWalletLoadForMutation();
        synchronized (walletInstallLock) {
            if (!replaceInstalled && hasInstalledWallet()) {
                log.warn("refusing to install a created or restored wallet: a saved wallet is already installed");
                return WalletInstallResult.ALREADY_INSTALLED;
            }
            return setWallet(newWallet) ? WalletInstallResult.INSTALLED : WalletInstallResult.REFUSED;
        }
    }

    public boolean setWallet(Wallet newWallet) throws GeneralSecurityException, IOException {
        // Outside the lock: the deferred load must never wait on it.
        awaitDeferredWalletLoadForMutation();
        synchronized (walletInstallLock) {
            return setWalletLocked(newWallet);
        }
    }

    private boolean setWalletLocked(Wallet newWallet) throws GeneralSecurityException, IOException {
        if (isWalletReplacementRefused()) {
            log.warn("refusing to install a created or restored wallet: a wipe marker is on disk");
            return false;
        }
        // The deferred-load wait is the callers' (installWallet, setWallet),
        // before they take walletInstallLock: never while holding it.
        EnumSet<AuthenticationKeyChain.KeyChainType> authKeyTypes = EnumSet.of(
                AuthenticationKeyChain.KeyChainType.MASTERNODE_OWNER,
                AuthenticationKeyChain.KeyChainType.MASTERNODE_VOTING,
                AuthenticationKeyChain.KeyChainType.MASTERNODE_OPERATOR,
                AuthenticationKeyChain.KeyChainType.MASTERNODE_PLATFORM_OPERATOR,
                AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY,
                AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY_FUNDING,
                AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY_TOPUP,
                AuthenticationKeyChain.KeyChainType.INVITATION_FUNDING
        );
        // Installed, not committed: until its primary is first saved (by
        // saveWalletAndFinalizeInitialization(), or an ordinary saveWallet()
        // that arms the backup-replacement marker first), no key backup
        // may be published from it or from the wallet it replaces (see
        // committedWallet). Under the backup-write lock, so a write that
        // checked the previous wallet is current finishes first.
        AtomicFileWriter.runExclusive(() -> this.wallet = newWallet);
        // Outside the lock above (a listener writes through AtomicFileWriter):
        // what the previous wallet file held durably is not in this one.
        reportWalletChangedToContactPayments();
        walletStateFlow.setValue(newWallet);
        // TODO: move to a wallet creation class
        if (!wallet.hasKeyChain(Constants.BIP44_PATH)) {
            wallet.addKeyChain(Constants.BIP44_PATH);
        }

        if (wallet.getKeyChainExtensions().containsKey(AuthenticationGroupExtension.EXTENSION_ID)) {
            authenticationGroupExtension = (AuthenticationGroupExtension) wallet.getKeyChainExtensions().get(AuthenticationGroupExtension.EXTENSION_ID);
            if (authKeyTypes.stream().anyMatch(keyType -> authenticationGroupExtension.getKeyChain(keyType) == null)) {
                // if the wallet is encrypted, don't add these keys
                if (!wallet.isEncrypted()) {
                    authenticationGroupExtension.addKeyChains(
                            wallet.getParams(),
                            wallet.getKeyChainSeed(),
                            authKeyTypes
                    );

                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY);
                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY_FUNDING);
                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY_TOPUP);
                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.INVITATION_FUNDING);

                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.MASTERNODE_OWNER);
                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.MASTERNODE_VOTING);
                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.MASTERNODE_OPERATOR);
                    authenticationGroupExtension.freshKey(AuthenticationKeyChain.KeyChainType.MASTERNODE_PLATFORM_OPERATOR);
                    authenticationGroupExtension.setWallet(wallet);
                }
            }
        }
        WalletEx walletEx = (WalletEx) wallet;
        if (walletEx.getCoinJoin() != null) {
            // Mixing was removed from the app, but wallets that mixed in the past still hold
            // funds on the CoinJoin keychain. Initializing it here keeps those UTXOs
            // recognized and spendable through the regular send flow.
            walletEx.initializeCoinJoin(null, 0);
        }

        // Phase 5d restore/new-wallet cutover: setWallet is called ONLY by
        // onboarding after CREATING or RESTORING a wallet (a normal launch
        // and an app upgrade both load via loadWalletFromProtobuf, not here),
        // so this is exactly the "fresh wallet setup happening now" seam. A
        // freshly created/restored wallet has no already-synced dashj balance
        // to protect, so make the SDK L1-primary from the start (dashj held,
        // SDK does the fast initial sync). Fire-and-forget on the app IO scope:
        // the restore-from-FILE caller invokes setWallet on the MAIN thread, so
        // this must NOT block on DataStore I/O. The commit self-gates on the SDK
        // L1 flag and is a no-op if already committed; the home screen reads
        // cutover state reactively.
        //
        // An UPGRADE install never reaches here (it loads via
        // loadWalletFromProtobuf) — it commits at the finalizeInitialization
        // seam below instead. But the converse is NOT true: a fresh
        // create/restore reaches BOTH seams, because onboarding's PIN step calls
        // saveWalletAndFinalizeInitialization() -> finalizeInitialization()
        // afterwards. That is why this call also latches
        // "freshWalletSetupThisLaunch" inside the coordinator, which suppresses
        // the one-time UPGRADE sync explainer the other seam would otherwise arm.
        cutoverCoordinator.commitForFreshWalletSetupAsync();
        return true;
    }

    public void saveWalletAndFinalizeInitialization() {
        // The previous key backup stays in place until the replacement's is
        // written over it: it is the only recovery input if this primary save
        // fails. A death between the two saves leaves a backup of another
        // wallet beside the new primary, so the replacement's backup is owed
        // durably BEFORE the primary save, and afterLoadWallet()'s maintenance
        // pays it (see BackupReplacementState). Without the marker the
        // primary must not be saved, exactly as when the save itself fails.
        //
        // The marker carries a fresh generation, and only this generation's
        // completion below may clear it: startup maintenance can be repairing
        // the previous wallet's backup concurrently, and its completion must
        // not discharge this replacement's obligation.
        final BackupReplacementState.Generation replacement;
        // Before the lock, never under it (see installWallet).
        awaitDeferredWalletLoadForMutation();
        // Under walletInstallLock: this save is what makes the installed
        // wallet the saved one (hasInstalledWallet), so no install may pass
        // its check in between (see installWallet).
        synchronized (walletInstallLock) {
            try {
                replacement = BackupReplacementState.INSTANCE.arm(walletFile.getParentFile());
            } catch (final IOException x) {
                throw new RuntimeException(x);
            }
            // Commits the replacement (committedWallet): from here on its backup
            // may be published, and the previous wallet's may not. The obligation
            // is already armed above, so this save arms nothing of its own: a
            // second arm would replace this generation and leave the completion
            // below unable to clear the marker. A generation an earlier ordinary
            // save armed for this wallet was just overwritten by ours.
            saveWalletLocked(true);
        }
        // Unlike backupWallet(), a failure here propagates: the flags below
        // must not be cleared while the replacement has no key backup.
        try {
            writeWalletBackup();
        } catch (final IOException x) {
            throw new RuntimeException(x);
        }
        // The backup is this wallet's now; a marker that cannot be removed
        // only costs the next startup a rewrite. A newer arm (another
        // replacement installed meanwhile) is left for its own writer.
        BackupReplacementState.INSTANCE.complete(walletFile.getParentFile(), replacement);

        config.armBackupReminder();

        // Onboarding may have replaced a wallet after a degraded startup.
        // Clear that old verdict only after the replacement and its backup
        // have been saved; any persistence failure above must retain it.
        walletLoadFailed = false;
        walletLoadSkippedSafeMode = false;
        walletRecoveryFromSeedNeeded = false;
        recoveredWalletPersistencePending = false;

        finalizeInitialization();
    }

    public void finalizeInitialization() {
        long _t = System.currentTimeMillis();
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_FINALIZE_INIT_BEGIN, "FINALIZE_INIT_BEGIN");
        // TODO, put this in a different place. maybe SecurityInitilizer
        // TODO, can we remove this?
        try {
            SecurityGuard securityGuard = SecurityGuard.getInstance();
            List<String> mnemonicWords = platformRepo.getWalletSeed().getMnemonicCode();
            if (mnemonicWords != null) {
                securityGuard.ensureMnemonicFallbacks(mnemonicWords);
                log.info("Mnemonic-based fallbacks ensured");
            }
            boolean success = securityGuard.ensurePinFallback(securityGuard.retrievePin());
            if (success) {
                log.info("PIN-based fallback added successfully");
            }
        } catch (Exception e) {
            log.error("Failed to ensure mnemonic-based fallbacks", e);
            // Don't crash - app can continue with primary+PIN fallback only
        }
        log.info("STARTUP finalizeInit: securityGuard done in {}ms", System.currentTimeMillis() - _t); _t = System.currentTimeMillis();

        dashSystemService.getSystem().initDash(true, true, Constants.SYNC_FLAGS, Constants.VERIFY_FLAGS);
        log.info("STARTUP finalizeInit: initDash done in {}ms", System.currentTimeMillis() - _t); _t = System.currentTimeMillis();
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_INIT_DASH_DONE, "INIT_DASH_DONE");

        if (config.versionCodeCrossed((int)packageInfoProvider.getVersionCode(), VERSION_CODE_SHOW_BACKUP_REMINDER)
                && !wallet.getImportedKeys().isEmpty()) {
            log.info("showing backup reminder once, because of imported keys being present");
            config.armBackupReminder();
        }

        config.updateLastVersionCode((int)packageInfoProvider.getVersionCode());

        if (config.getTaxCategoryInstallTime() == 0) {
            config.setTaxCategoryInstallTime(System.currentTimeMillis());
        }

        // Before afterLoadWallet(), not after: it arms the wallet autosave
        // (dashj's temp is a "*.tmp" in this same directory) and starts the
        // maintenance thread, whose owed-backup repair writes
        // key-backup-protobuf.tmp. Sweeping "*.tmp" after them could delete a
        // temp mid-write, failing a repair this session never retries.
        cleanupFiles();

        afterLoadWallet();
        log.info("STARTUP finalizeInit: afterLoadWallet done in {}ms", System.currentTimeMillis() - _t); _t = System.currentTimeMillis();
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_AFTER_LOAD_WALLET_DONE, "AFTER_LOAD_WALLET_DONE");
        removeCrowdNodeData();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannels();
        }

        if (Constants.SUPPORTS_PLATFORM) {
            // Catch-degrade: initPlatform kicks the SDK bind + L1 engine +
            // cutover services. A failure here must not stop the app from
            // opening — the wallet UI still works from the display cache.
            runStartupStage(StartupBreadcrumbs.STAGE_PLATFORM_INIT_KICKED, "PLATFORM_INIT_KICKED",
                    this::initPlatform);
        }
        log.info("STARTUP finalizeInit: initPlatform+channels done in {}ms", System.currentTimeMillis() - _t); _t = System.currentTimeMillis();
        // Catch-degrade: third-party integration setup must never block the
        // wallet from opening.
        runStartupStage(-1, "INTEGRATIONS", () -> {
            initUphold();
            initCoinbase();
            initDashSpend();
            WalletApplicationExt.INSTANCE.clearCachedAddresses(this);
        });
        log.info("STARTUP finalizeInit: integrations done in {}ms", System.currentTimeMillis() - _t);
    }

    private void initUphold() {
        //Uses Sha256 hash of excerpt of xpub as Uphold authentication salt
        String xpub = wallet.getWatchingKey().serializePubB58(Constants.NETWORK_PARAMETERS);
        byte[] xpubExcerptHash = Sha256Hash.hash(xpub.substring(4, 15).getBytes());
        String authenticationHash = Sha256Hash.wrap(xpubExcerptHash).toString();

        UpholdConstants.CLIENT_ID = BuildConfig.UPHOLD_CLIENT_ID;
        UpholdConstants.CLIENT_SECRET = BuildConfig.UPHOLD_CLIENT_SECRET;
        UpholdConstants.INSTANCE.initialize(Constants.NETWORK_PARAMETERS.getId().contains("test"));
        UpholdClient.init(getApplicationContext(), authenticationHash, upholdConfig);
        LiquidClient.Companion.init(getApplicationContext(), authenticationHash);
    }

    private void initPlatform() {
        platformSyncService.init();
    }

    private void initCoinbase() {
        CoinBaseClientConstants.CLIENT_ID = BuildConfig.COINBASE_CLIENT_ID;
        CoinBaseClientConstants.CLIENT_SECRET = BuildConfig.COINBASE_CLIENT_SECRET;
    }

    private void initDashSpend() {
        // there is nothing to set for now. No client id or client secret.
        // X-Client-Id will be set as "dcg_android"
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void createNotificationChannels() {
        // Transactions
        createNotificationChannel(Constants.NOTIFICATION_CHANNEL_ID_TRANSACTIONS,
                R.string.notification_transactions_channel_name,
                R.string.notification_transactions_channel_description,
                NotificationManager.IMPORTANCE_HIGH);

        // Synchronization
        createNotificationChannel(Constants.NOTIFICATION_CHANNEL_ID_ONGOING,
                R.string.notification_synchronization_channel_name,
                R.string.notification_synchronization_channel_description,
                NotificationManager.IMPORTANCE_LOW);

        // Generic notifications
        createNotificationChannel(Constants.NOTIFICATION_CHANNEL_ID_GENERIC,
                R.string.notification_generic_channel_name,
                R.string.notification_generic_channel_description,
                NotificationManager.IMPORTANCE_HIGH);

        // Push notifications
        createNotificationChannel(getString(R.string.fcm_notification_channel_id),
                R.string.notification_push_channel_name,
                R.string.notification_push_channel_description,
                NotificationManager.IMPORTANCE_HIGH);

        //DashPay
        createNotificationChannel(Constants.NOTIFICATION_CHANNEL_ID_DASHPAY,
                R.string.notification_dashpay_channel_name,
                R.string.notification_dashpay_channel_description,
                NotificationManager.IMPORTANCE_LOW);

        // Incoming contact requests. Separate from the DashPay channel above on purpose: that one
        // is IMPORTANCE_LOW for the identity-creation progress notification, and a channel's
        // importance cannot be changed once the system has created it.
        createNotificationChannel(Constants.NOTIFICATION_CHANNEL_ID_CONTACTS,
                R.string.notification_contacts_channel_name,
                R.string.notification_contacts_channel_description,
                NotificationManager.IMPORTANCE_HIGH);
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void createNotificationChannel(String channelId, @StringRes int channelName,
                                           @StringRes int channelDescription, int importance) {
        CharSequence name = getString(channelName);
        String description = getString(channelDescription);

        NotificationChannel channel = new NotificationChannel(channelId, name, importance);
        channel.setDescription(description);

        if (Constants.NOTIFICATION_CHANNEL_ID_TRANSACTIONS.equals(channelId)) {
            AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .build();
            Uri soundUri = Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.coins_received);
            channel.setSound(soundUri, attributes);
        }

        // Register the channel with the system; you can't change the importance
        // or other notification behaviors after this
        NotificationManager notificationManager = getSystemService(NotificationManager.class);
        if (notificationManager != null) {
            notificationManager.createNotificationChannel(channel);
        }
    }


    private void afterLoadWallet() {
        wallet.setSaveOnNextBlock(false);
        // Size-aware autosave debounce (Phase 1a item 6): a 62 MB wallet
        // must not be re-serialized every 5 s during a sync burst. The delay
        // follows the same heap-derived soft limit as the parse guard; see
        // WalletFileSizeGuard.autosaveDelayMs. A fresh wallet has no file yet
        // (length 0) and keeps the historical 5 s.
        final long walletFileSize = walletFile.length();
        final long autosaveDelayMs = WalletFileSizeGuard.autosaveDelayMs(walletFileSize, largeMemoryClassMb());
        if (autosaveDelayMs != Constants.Files.WALLET_AUTOSAVE_DELAY_MS) {
            log.info("wallet autosave debounce raised to {} ms for a {} byte wallet file", autosaveDelayMs, walletFileSize);
        }
        // The listener numbers each autosave (WalletSaveTracker): state dashj
        // only makes durable on its next save — a contact payment's advanced
        // sending key — learns from it when that save has landed.
        wallet.autosaveToFile(walletFile, autosaveDelayMs, TimeUnit.MILLISECONDS,
                WalletSaveTracker.APP.autosaveListener());
        final Wallet walletForMaintenance = wallet;

        // did blockchain rescan fail
        if (config.isResetBlockchainPending()) {
            log.info("failed to finish reset earlier, performing now...");
            deleteBlockchainFiles();
            Toast.makeText(this, "finishing blockchain rescan", Toast.LENGTH_LONG).show();
            WalletApplicationExt.INSTANCE.clearDatabasesForRescan(this);
            config.clearResetBlockchainPending();
        }

        // DEFERRED O(wallet) maintenance — off the critical launch path. Both
        // walks scale with wallet size (cleanup iterates transactions under the
        // wallet lock; backupWallet builds the FULL Protos.Wallet tree — a
        // multi-hundred-MB transient on a very large CoinJoin wallet — before
        // stripping transactions). Neither is needed for the UI to come up, and
        // on a huge wallet doing them synchronously inside Application.onCreate
        // risks the exact startup ANR/OOM crash-loop this launch path is being
        // hardened against. Failures degrade (log + non-fatal trace), never crash.
        new Thread(() -> {
            try {
                // clean up spam
                try {
                    walletForMaintenance.cleanup();
                } catch (IllegalStateException x) {
                    // Catch an inconsistent exception here and reset the blockchain.  This is for loading older wallets that had
                    // txes with fees that were too low or dust that were stuck and could not be sent.  In a later version
                    // the fees were fixed, then those stuck transactions became inconsistent and the exception is thrown.
                    if (x.getMessage() != null && x.getMessage().contains("Inconsistent spent tx:")) {
                        deleteBlockchainFiles();
                    } else {
                        throw x;
                    }
                }

                // Bound to the wallet this load installed, never to whatever
                // the mutable field holds by the time this thread gets here.
                maintainKeyBackup(walletForMaintenance);
            } catch (final Throwable t) {
                log.error("deferred wallet maintenance failed — continuing degraded", t);
                try {
                    CrashReporter.saveBackgroundTrace(t, packageInfoProvider.getPackageInfo());
                } catch (final Throwable ignored) {
                }
            }
        }, "wallet-startup-maintenance").start();

        // setup WalletBalanceObserver
        walletBalanceObserver = new WalletBalanceObserver(wallet, walletUIConfig);

        // Parity-free cutover (QA directive): make the SDK L1-primary from the FIRST
        // launch for EVERY wallet — UPGRADES included, not just fresh create/restore
        // (which commit in setWallet). Each Phase-1 function is tested AFTER cutover, so
        // dashj should never have to dual-run and parity-match before the SDK takes over.
        // Idempotent (no-op once CUT_OVER) and self-gated on USE_KOTLIN_SDK_L1_SHADOW, so
        // it stays inert when the SDK L1 engine is off.
        //
        // The UPGRADE variant: identical commit, but it also arms the one-time
        // sync explainer when this launch is the one that actually flips the
        // state AND the previous version was pre-11.10 (see
        // CutoverCoordinator.commitForUpgradedWalletAsync).
        //
        // NOTE this seam is NOT upgrade-only. It runs on every launch that
        // loads the wallet from the protobuf (WalletApplication:936) AND at the
        // end of onboarding, because SetPinViewModel.initWallet() calls
        // saveWalletAndFinalizeInitialization() -> finalizeInitialization()
        // right after setWallet() created/restored the wallet. So a fresh
        // create/restore DOES reach here; the coordinator suppresses the
        // explainer for it via the freshWalletSetupThisLaunch latch that
        // setWallet's commit sets synchronously.
        //
        // config.lastVersionCode is the versionCode recorded by the PREVIOUS
        // launch (0 on a never-run install). It is a final field captured when
        // Configuration was constructed, so it still holds the pre-upgrade
        // value here even though finalizeInitialization already persisted this
        // launch's code via config.updateLastVersionCode() — and it is stable
        // no matter which of the two afterLoadWallet() call paths runs first.
        // Phase 1b item 8: when this launch moves an EXISTING wallet to
        // CUT_OVER, the SDK is about to replay from birth while the row still
        // says dashj is synced. Mark the replay as started so the service
        // stays alive (item 7) and the home screen reads syncing, not 100%.
        cutoverCoordinator.commitForUpgradedWalletAsync(config.lastVersionCode, () -> {
            blockchainStateDataProvider.markReplayStartedForSdkTakeover();
            return kotlin.Unit.INSTANCE;
        });
    }

    private void deleteBlockchainFiles() {
        File blockChainFile = new File(getDir("blockstore", Context.MODE_PRIVATE), Constants.Files.BLOCKCHAIN_FILENAME);
        blockChainFile.delete();
        File headerChainFile = new File(getDir("blockstore", Context.MODE_PRIVATE), Constants.Files.HEADERS_FILENAME);
        headerChainFile.delete();
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private void initLogging() {
        // create log dir
        final File logDir = new File(getFilesDir(), "log");
        logDir.mkdir();

        // migrate old logs
        final File oldLogDir = getDir("log", MODE_PRIVATE);
        if (oldLogDir.exists()) {
            //noinspection ConstantConditions
            for (final File logFile : oldLogDir.listFiles())
                if (logFile.isFile() && logFile.length() > 0)
                    logFile.renameTo(new File(logDir, logFile.getName()));
            oldLogDir.delete();
        }

        final File logFile = new File(logDir, "wallet.log");

        final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();

        final LogMarkerFilter markerFilter = new LogMarkerFilter();
        markerFilter.addAcceptedMarker("PUBLISH");
        final PatternLayoutEncoder filePattern = new PatternLayoutEncoder();
        filePattern.setContext(context);
        filePattern.setPattern("%d{HH:mm:ss,UTC} [%thread] %logger{0} - %msg%n");
        filePattern.start();

        final RollingFileAppender<ILoggingEvent> fileAppender = new RollingFileAppender<ILoggingEvent>();
        fileAppender.setContext(context);
        fileAppender.setFile(logFile.getAbsolutePath());

        final SizeAndTimeBasedRollingPolicy<ILoggingEvent> rollingPolicy = new SizeAndTimeBasedRollingPolicy<ILoggingEvent>();
        rollingPolicy.setContext(context);
        rollingPolicy.setParent(fileAppender);
        rollingPolicy.setFileNamePattern(logDir.getAbsolutePath() + "/wallet.%i.%d{yyyy-MM-dd,UTC}.log.gz");
        rollingPolicy.setMaxHistory(20);
        rollingPolicy.setMaxFileSize(FileSize.valueOf("10MB"));
        rollingPolicy.setTotalSizeCap(FileSize.valueOf("200MB"));
        rollingPolicy.start();


        fileAppender.setEncoder(filePattern);
        fileAppender.setRollingPolicy(rollingPolicy);
        fileAppender.addFilter(markerFilter);
        fileAppender.start();

        final PatternLayoutEncoder logcatTagPattern = new PatternLayoutEncoder();
        logcatTagPattern.setContext(context);
        logcatTagPattern.setPattern("%logger{0}");
        logcatTagPattern.start();

        final PatternLayoutEncoder logcatPattern = new PatternLayoutEncoder();
        logcatPattern.setContext(context);
        logcatPattern.setPattern("[%thread] %msg%n");
        logcatPattern.start();

        final LogcatAppender logcatAppender = new LogcatAppender();
        logcatAppender.setContext(context);
        logcatAppender.setTagEncoder(logcatTagPattern);
        logcatAppender.setEncoder(logcatPattern);
        logcatAppender.addFilter(markerFilter);
        logcatAppender.start();

        final ch.qos.logback.classic.Logger log = context.getLogger(Logger.ROOT_LOGGER_NAME);
        log.addAppender(fileAppender);
        log.addAppender(logcatAppender);
        log.setLevel(Level.INFO);

        // Log diet (docs/upgrade-memory-and-sync-plan.md, Phase 1a item 5).
        // dashj's InstantSend/quorum machinery logs at INFO per islock and per
        // quorum lookup: in the reference install's crash minute (2026-09-15
        // 12:17 UTC) about 27,000 of the 28,000 lines were these three loggers
        // and the per-transaction metadata lines below, and one of the three
        // OutOfMemoryErrors fired inside logback itself. WARN keeps every
        // real problem ("signature has already", CRITICAL, timeouts) and drops
        // the chatter. dashj runs only for the Tools > dashj sync diagnostic
        // now, but the diagnostic must not be able to fill the log either.
        for (final String noisyDashjLogger : new String[] {
                "org.bitcoinj.quorums.InstantSendManager",
                "org.bitcoinj.quorums.SPVQuorumManager",
                "org.bitcoinj.quorums.SigningManager" }) {
            context.getLogger(noisyDashjLogger).setLevel(Level.WARN);
        }

        // dashj's peer-timeout diagnostic WARN-logs a full thread dump on
        // EVERY peer timeout (96 dumps = 118k log lines in one flapping
        // session, starving I/O). Keep at most one dump per interval; all
        // other lines on that logger (Timed out / TIMEOUT CAUSE / CRITICAL)
        // pass untouched. See PeerTimeoutDumpThrottle.
        context.addTurboFilter(new de.schildbach.wallet.util.PeerTimeoutDumpThrottle());

        // The Rust/SDK `log::` facade goes to logcat ONLY (android_logger, tag
        // "DashSDK", installed in JNI_OnLoad). Remote testers cannot run adb,
        // so those lines were invisible in every uploaded report. Copy them
        // into this pipeline — on a daemon thread, bounded, fail-soft — so
        // they land in wallet.log and ride along with the support report.
        // See NativeLogBridge.
        de.schildbach.wallet.util.NativeLogBridge.INSTANCE.start();
    }

    @Deprecated(message = "Inject Configuration instead")
    public Configuration getConfiguration() {
        return config;
    }

    @Override
    public Wallet getWallet() {
        awaitDeferredWalletLoad();
        return wallet;
    }

    /**
     * Whether a wallet is loaded, safe to ask from any thread. The wallet field is not volatile,
     * so a background thread reading it can go on seeing a wallet a wipe has already removed;
     * the state flow is updated alongside it and publishes the change to every thread.
     */
    public boolean hasWallet() {
        return walletStateFlow.getValue() != null;
    }

    private final MutableStateFlow<Wallet> walletStateFlow = StateFlowKt.MutableStateFlow(null);
    @NonNull
    @Override
    public
    Flow<Wallet> observeWallet() {
        return walletStateFlow;
    }

    @Nullable
    @Override
    public AuthenticationGroupExtension getAuthenticationGroupExtension() {
        awaitDeferredWalletLoad();
        return authenticationGroupExtension;
    }

    @Override
    @NonNull
    public TransactionBag getTransactionBag() {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            throw new IllegalStateException("Wallet is null");
        }

        return wallet;
    }

    private void loadWalletFromProtobuf() {
        if (loadAndCheckWallet()) {
            publishLoadedWallet();
        }
    }

    /** Publish the loaded, checked wallet and finish initialisation. Main thread. */
    private void publishLoadedWallet() {
        walletStateFlow.setValue(wallet);
        finalizeInitialization();
    }

    /**
     * Parse the wallet file (with every recovery path) and check it. Safe off
     * the main thread: its Toasts are posted to the main looper. Returns true
     * when a loaded, consistent wallet is in {@link #wallet}; false when the
     * launch opens degraded.
     */
    private boolean loadAndCheckWallet() {
        // PRE-PARSE SIZE GUARD (empirically grounded — see WalletFileSizeGuard):
        // the parse peaks at ~8x the file size in heap, and a >=2GB file is
        // unparseable at ANY heap size (protobuf's 2GiB CodedInputStream wall;
        // the WRITE side streams past it silently). Decide BEFORE touching the
        // parser whether this file can possibly load.
        final long fileSize = walletFile.length();
        final int largeMemoryClassMb = largeMemoryClassMb();
        final WalletFileSizeGuard.Verdict sizeVerdict = WalletFileSizeGuard.verdict(fileSize, largeMemoryClassMb);
        if (sizeVerdict != WalletFileSizeGuard.Verdict.NORMAL) {
            log.warn("wallet file size guard: {} bytes, largeHeap {}MB, soft limit {} bytes -> {}",
                    fileSize, largeMemoryClassMb, WalletFileSizeGuard.softLimitBytes(largeMemoryClassMb), sizeVerdict);
        }

        if (sizeVerdict == WalletFileSizeGuard.Verdict.UNPARSEABLE) {
            // The file is beyond the point of no return by construction — do
            // NOT attempt the parse (the attempt OOM-crash-loops the launch on
            // any real device and can never succeed). Preserve the file
            // untouched under a timestamped name (forensics + safety, never
            // delete) and go straight to the deliberate key-backup recovery.
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_FILE_OVERSIZE, "WALLET_FILE_OVERSIZE",
                    "size=" + fileSize + " hardLimit=" + WalletFileSizeGuard.HARD_LIMIT_BYTES);
            final File preserved = WalletFileSizeGuard.preserveAside(walletFile, "oversize");
            log.error("wallet file is {} bytes (>= {} hard limit) — unparseable by construction; "
                    + "preserved as '{}', recovering from the key backup", fileSize,
                    WalletFileSizeGuard.HARD_LIMIT_BYTES, preserved != null ? preserved.getName() : "(rename failed)");
            wallet = restoreWalletFromBackup();
            adoptAuthenticationGroupExtension();
        } else {
            FileInputStream walletStream = null;
            boolean parsed = false;
            // TIME guard, the companion to the size guard above. The DashPay
            // friend-key-chain crash loop was a 2.5MB wallet that took MINUTES
            // to parse: the parse cannot be interrupted safely, so the watchdog
            // records the over-budget launch and arms the crash-loop breaker so
            // the NEXT launch opens in safe mode if this one dies.
            final WalletLoadBudget.Watchdog budget = WalletLoadBudget.arm(WalletLoadBudget.DEFAULT_BUDGET_MS, () -> {
                log.error("wallet load exceeded its {}ms budget ({} DashPay friend chains still deriving) — "
                                + "arming safe mode for the next launch",
                        WalletLoadBudget.DEFAULT_BUDGET_MS, FriendKeyChainLookahead.pendingCount());
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_OVERBUDGET, "WALLET_LOAD_OVERBUDGET",
                        "budgetMs=" + WalletLoadBudget.DEFAULT_BUDGET_MS
                                + " pendingFriendChains=" + FriendKeyChainLookahead.pendingCount());
                StartupBreadcrumbs.armSafeModeOnNextDeath();
            });
            try {
                final Stopwatch watch = Stopwatch.createStarted();
                walletStream = new FileInputStream(walletFile);
                // Keep the DashPay friend-key-chain lookahead OFF the parse:
                // 100+33 keys per CONTACT chain is ~1.2s each on a real device
                // and blocks Application.onCreate for minutes on a wallet with
                // many contacts. The identical derivations run on a background
                // pool right after this, and the blockchain service waits for
                // them before the wallet is attached to the peer group — so the
                // watched-key set is unchanged. See FriendKeyChainLookahead.
                // ...and, since 11.10.61, the derived window PERSISTS in a side
                // file so the derivation happens once instead of on every launch
                // (the tester's log: 215 chains, ~159s of EC derivation, every
                // single time). The wallet protobuf itself stays at its small
                // 11.10.58 shape. See FriendKeyChainLookaheadStore.
                FriendKeyChainLookahead.reset();
                FriendKeyChainLookahead.useStore(walletFile);
                final WalletProtobufSerializer serializer = new WalletProtobufSerializer();
                serializer.setKeyChainFactory(FriendKeyChainLookahead.deferringFactory());
                wallet = serializer.readWallet(walletStream, false, walletFactory.getExtensions(Constants.NETWORK_PARAMETERS));

                adoptAuthenticationGroupExtension();
                if (!wallet.getParams().equals(Constants.NETWORK_PARAMETERS))
                    throw new UnreadableWalletException("bad wallet network parameters: " + wallet.getParams().getId());

                log.info("wallet loaded from: '{}', took {} ({} DashPay friend chains deferred)", walletFile, watch,
                        FriendKeyChainLookahead.deferredCount());
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_PROTOBUF_PARSED,
                        "WALLET_PROTOBUF_PARSED", "took=" + watch
                                + " deferredFriendChains=" + FriendKeyChainLookahead.deferredCount());
                // Overlap the deferred derivations with the rest of startup.
                parsed = true;
                // This is the wallet the primary holds; startup maintenance
                // may back it up (and only it) until a replacement commits.
                markWalletCommitted(wallet);
                FriendKeyChainLookahead.completeAsync();
            } catch (final FileNotFoundException x) {
                log.error("problem loading wallet", x);

                showLoadToast(x.getClass().getName());

                wallet = restoreWalletFromBackup();
                adoptAuthenticationGroupExtension();
            } catch (final UnreadableWalletException x) {
                log.error("problem loading wallet", x);

                showLoadToast(x.getClass().getName());

                wallet = restoreWalletFromBackup();
                adoptAuthenticationGroupExtension();
            } catch (final OutOfMemoryError oom) {
                if (sizeVerdict == WalletFileSizeGuard.Verdict.RISKY) {
                    // EXPECTED failure mode of a risky-size file (>= min(heap/10,
                    // 100MB) — the measured 8x parse multiplier leaves no
                    // headroom): route to the same deliberate recovery as the
                    // hard guard instead of crash-looping. Preserve the file
                    // aside first so the next launch cannot re-trip the OOM.
                    log.error("OOM parsing a RISKY-size wallet file ({} bytes, largeHeap {}MB) — "
                            + "preserving the file and recovering from the key backup", fileSize, largeMemoryClassMb);
                    StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_PARSE_OOM_RECOVERED,
                            "WALLET_PARSE_OOM_RECOVERED", "size=" + fileSize);
                    try {
                        CrashReporter.saveBackgroundTrace(oom, packageInfoProvider.getPackageInfo());
                    } catch (final Throwable ignored) {
                    }
                    WalletFileSizeGuard.preserveAside(walletFile, "oomed");
                    wallet = restoreWalletFromBackup();
                    adoptAuthenticationGroupExtension();
                } else {
                    // A NORMAL-size file OOMing is anomalous (not provably the
                    // file's fault) — do NOT wipe anything; let the onCreate
                    // catch-degrade open the app for crash reporting with the
                    // wallet file untouched.
                    throw oom;
                }
            } finally {
                final long loadMs = budget.disarm();
                if (WalletLoadBudget.isOverBudget(loadMs, WalletLoadBudget.DEFAULT_BUDGET_MS)) {
                    log.warn("wallet load finished OVER budget: {}ms (budget {}ms)",
                            loadMs, WalletLoadBudget.DEFAULT_BUDGET_MS);
                }
                if (!parsed) {
                    // The parse was abandoned (recovery path took over): its
                    // deferred chains belong to a wallet nobody holds, so drop
                    // them instead of deriving keys for an orphan object graph.
                    FriendKeyChainLookahead.reset();
                }
                if (walletStream != null) {
                    try {
                        walletStream.close();
                    } catch (final IOException x) {
                        // swallow
                    }
                }
            }
        }

        if (wallet != null) {
            wallet.setRiskAnalyzer(new AllowLockTimeRiskAnalysis.OfflineAnalyzer(config.getBestHeightEver(), System.currentTimeMillis()/1000));

            if (!isWalletConsistent(wallet)) {
                showLoadToast("inconsistent wallet: " + walletFile);

                wallet = restoreWalletFromBackup();
                adoptAuthenticationGroupExtension();
            }
        }

        if (wallet == null) {
            // Every recovery avenue is exhausted (primary unusable AND the key
            // backup missing/unreadable — restoreWalletFromBackup() already set
            // walletRecoveryFromSeedNeeded). Open DEGRADED instead of throwing:
            // OnboardingActivity shows the "restore from your recovery phrase"
            // state plus the crash report. NOTHING is wiped or overwritten.
            walletLoadFailed = true;
            log.error("wallet load AND key-backup recovery both failed — opening degraded "
                    + "(restore from seed required)");
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_LOAD_FAILED, "WALLET_LOAD_FAILED",
                    "recovery exhausted; restore from seed required");
            return false;
        }

        if (!wallet.getParams().equals(Constants.NETWORK_PARAMETERS))
            throw new Error("bad wallet network parameters: " + wallet.getParams().getId());
        // Keep the recovered keys in memory, but do not start wallet services
        // or publish a usable wallet until the primary copy is durable.
        if (recoveredWalletPersistencePending)
            return false;
        // Covers both a backup recovery in this launch and one whose reset a
        // previous process died before completing. Only the in-process half:
        // the blockchain service performs the store/database reset in its
        // onCreate, before it opens anything, whichever start creates it, so
        // no ACTION_RESET_BLOCKCHAIN is queued (it would reset a second time).
        // An unreadable marker counts as pending (see isRecoveryResetPending).
        if (isRecoveryResetPending()) {
            log.info("recovered wallet still owes a blockchain reset — the blockchain service performs it");
            resetBlockchainInProcess();
        }
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_CONSISTENCY_CHECKED, "WALLET_CONSISTENCY_CHECKED");
        return true;
    }

    /** A load-path Toast, safe from any thread. */
    private void showLoadToast(final String text) {
        final Runnable show = () -> Toast.makeText(WalletApplication.this, text, Toast.LENGTH_LONG).show();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            show.run();
        } else {
            new Handler(Looper.getMainLooper()).post(show);
        }
    }

    /** The device's largeHeap limit in MB (the manifest sets largeHeap="true"), conservative fallback. */
    private int largeMemoryClassMb() {
        try {
            final ActivityManager am = activityManager != null ? activityManager
                    : (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                return am.getLargeMemoryClass();
            }
        } catch (final Throwable t) {
            log.warn("failed to read largeMemoryClass", t);
        }
        // Conservative: a small assumed heap only lowers the RISKY threshold,
        // which still ATTEMPTS the parse — it only changes OOM routing.
        return 256;
    }

    /** Adopt the (re)loaded wallet's AuthenticationGroupExtension; no-op when no wallet. */
    private void adoptAuthenticationGroupExtension() {
        if (wallet == null) {
            return;
        }
        final WalletExtension extension = wallet.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID);
        if (extension != null) {
            this.authenticationGroupExtension = (AuthenticationGroupExtension) extension;
        }
    }

    /**
     * Consistency check that is SAFE on a very large wallet.
     *
     * <p>dashj's {@link Wallet#isConsistent()} swallows the {@link IllegalStateException} from
     * {@code isConsistentOrThrow()} and then logs {@code this.toString()} — a full textual dump of
     * EVERY transaction and EVERY key in the wallet, built as a single String. On a large mainnet
     * CoinJoin wallet (100k+ mixing transactions) that dump is a multi-hundred-megabyte allocation
     * on top of an already fully-inflated wallet, and it is emitted on the main thread from inside
     * {@code Application.onCreate}. The result is process death (heap exhaustion, or an LMK reap
     * once RSS balloons) before the app can reach its own recovery path — and because the wallet
     * file is unchanged, it repeats on every launch: a crash-loop that only a reinstall escapes.
     *
     * <p>Calling {@code isConsistentOrThrow()} directly gives the identical verdict and keeps the
     * diagnostic (the exception message names the offending transaction) without ever building the
     * dump. Returns false exactly where {@code isConsistent()} would have.
     */
    private boolean isWalletConsistent(final Wallet walletToCheck) {
        try {
            walletToCheck.isConsistentOrThrow();
            return true;
        } catch (final IllegalStateException x) {
            // Deliberately NOT logging walletToCheck.toString() — see the javadoc above.
            log.error("inconsistent wallet: {}", x.getMessage());
            return false;
        }
    }

    /**
     * Restore the transaction-stripped KEY backup ({@code key-backup-protobuf})
     * — the deliberate recovery for an unusable primary wallet file. Returns
     * {@code null} (and latches {@link #walletRecoveryFromSeedNeeded}) when the
     * backup itself is missing, unreadable, inconsistent or of another
     * network, or when a replacement's backup is still owed (the backup may be
     * the previous wallet's), before anything is persisted: this method must
     * NEVER throw out of {@code Application.onCreate} — the old
     * {@code Error("cannot read backup")} was itself a guaranteed crash loop.
     * The caller degrades into the safe-mode/report path instead.
     */
    @Nullable
    private Wallet restoreWalletFromBackup() {
        // REPLACEMENT PROVENANCE first, before the backup is read: setup keeps
        // the previous wallet's backup until the replacement's own backup is
        // written (see BackupReplacementState). While that is still owed, the
        // backup on disk may belong to the wallet the primary replaced — a
        // consistent, same-network wallet that is nevertheless the WRONG one
        // (other seed, or missing the replacement's imported keys). Recovering
        // from it would save it as the primary, and startup maintenance would
        // then rewrite the backup from it and clear the marker as if the
        // replacement had completed. So nothing is read, persisted or cleared:
        // the primary, the backup and both markers stay exactly as they are,
        // and the user restores from the recovery phrase (degraded screen).
        // An uninspectable marker counts as pending (fail closed).
        if (BackupReplacementState.INSTANCE.isPending(walletFile.getParentFile())) {
            log.error("primary wallet unusable while a replacement's key backup is still owed — the key "
                    + "backup may be the previous wallet's; not recovering from it (restore from seed required)");
            walletRecoveryFromSeedNeeded = true;
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_BACKUP_UNUSABLE,
                    "WALLET_BACKUP_REPLACEMENT_UNRESOLVED", "backup-replacement marker pending");
            return null;
        }

        InputStream is = null;

        try {
            is = openFileInput(Constants.Files.WALLET_KEY_BACKUP_PROTOBUF);
            final Wallet wallet = new WalletProtobufSerializer().readWallet(is, true, walletFactory.getExtensions(Constants.NETWORK_PARAMETERS));

            // Before anything is persisted: a recovery arms the reset marker
            // and overwrites the primary, and loadAndCheckWallet()'s own
            // network check only runs after this returns. A backup of another
            // network cannot recover this wallet, so it is unusable like an
            // unreadable one: seed recovery, primary and markers untouched.
            // (Not loadAndCheckWallet()'s Error: this must never throw out of
            // Application.onCreate.)
            if (!wallet.getParams().equals(Constants.NETWORK_PARAMETERS))
                throw new UnreadableWalletException("backup is for network " + wallet.getParams().getId()
                        + ", expected " + Constants.NETWORK_PARAMETERS.getId());

            if (!isWalletConsistent(wallet))
                throw new UnreadableWalletException("inconsistent backup");

            wallet.addKeyChain(Constants.BIP44_PATH);

            log.info("wallet restored from backup: '{}'", Constants.Files.WALLET_KEY_BACKUP_PROTOBUF);
            // The backup is an older state of the wallet: what only the lost
            // primary held durably (a contact payment's advanced sending key)
            // must be re-established on this one.
            reportWalletChangedToContactPayments();
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_RECOVERED_FROM_BACKUP,
                    "WALLET_RECOVERED_FROM_BACKUP");

            // The restored wallet is intentionally small and transaction-free,
            // and after SDK L1 cutover dashj may not dirty it again during the
            // session. Do not wait for autosave or graceful shutdown: publish
            // the primary wallet now so a kill immediately after recovery does
            // not strand the next launch on onboarding with only the backup on
            // disk.
            try {
                persistRecoveredWallet(wallet);
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_RECOVERED_FROM_BACKUP,
                        "WALLET_RECOVERED_PRIMARY_SAVED");
            } catch (final IOException x) {
                // Leave the persistence latch set: onboarding must show the
                // report/close screen, never Create/Restore. A cold launch
                // retries from the untouched key backup.
                log.error("wallet restored from backup but primary wallet save failed", x);
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_RECOVERED_FROM_BACKUP,
                        "WALLET_RECOVERED_PRIMARY_SAVE_FAILED",
                        x.getClass().getName() + ": " + x.getMessage());
                try {
                    CrashReporter.saveBackgroundTrace(x, packageInfoProvider.getPackageInfo());
                } catch (final Throwable ignored) {
                }
                return wallet;
            }

            // persistRecoveredWallet() armed the reset; the blockchain service
            // performs it before opening any store, and a failed save above
            // returns first, so the reset never escapes the persistence guard.
            // May run on the deferred load's worker, which has no Looper: a
            // direct Toast would throw here and fail a recovery that worked.
            showLoadToast(getString(R.string.toast_wallet_reset));

            // POST-RECOVERY GUARD: if the Tools "dashj sync (diagnostic)"
            // toggle is ON, force it OFF. With the toggle on, the un-held dashj
            // peergroup dirties the wallet continuously and the 5s autosave
            // rewrites an ever-growing file — the exact growth engine that can
            // balloon a wallet past the 2GB point of no return. The freshly
            // recovered small wallet must not start re-ballooning on its first
            // session. One-line user notice via Toast when it was actually on.
            // TODO(autosave-cap PR): the real fix is a size-aware autosave
            // policy (prune/cap, longer delay above a size threshold) — a
            // separate PR; this recovery-time toggle-off is the stopgap.
            WalletApplicationExt.INSTANCE.disableDashjSyncDiagnosticAfterRecovery(this);

            return wallet;
        } catch (final IOException x) {
            log.error("cannot read backup — wallet needs a restore from seed", x);
            walletRecoveryFromSeedNeeded = true;
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_BACKUP_UNUSABLE,
                    "WALLET_BACKUP_UNUSABLE", x.getClass().getName() + ": " + x.getMessage());
            try {
                CrashReporter.saveBackgroundTrace(x, packageInfoProvider.getPackageInfo());
            } catch (final Throwable ignored) {
            }
            return null;
        } catch (final UnreadableWalletException x) {
            log.error("cannot read backup — wallet needs a restore from seed", x);
            walletRecoveryFromSeedNeeded = true;
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_WALLET_BACKUP_UNUSABLE,
                    "WALLET_BACKUP_UNUSABLE", x.getClass().getName() + ": " + x.getMessage());
            try {
                CrashReporter.saveBackgroundTrace(x, packageInfoProvider.getPackageInfo());
            } catch (final Throwable ignored) {
            }
            return null;
        } finally {
            // `is` is still null when openFileInput() itself threw (no backup file at all).
            // Without this guard the finally block raises a NullPointerException that REPLACES
            // the real "cannot read backup" failure, destroying the only diagnostic we have.
            if (is != null) {
                try {
                    is.close();
                } catch (final IOException x) {
                    // swallow
                }
            }
        }
    }

    public void saveWallet() {
        saveWallet(false);
    }

    /**
     * @param backupAccountedFor true only when the caller has armed the
     *   backup-replacement marker itself (setup); see {@link #protobufSerializeWallet}.
     */
    @VisibleForTesting
    void saveWallet(final boolean backupAccountedFor) {
        awaitDeferredWalletLoadForMutation();
        // Every primary save can make an installed wallet the saved one
        // (hasInstalledWallet), so none may land between installWallet's
        // check and its install.
        synchronized (walletInstallLock) {
            saveWalletLocked(backupAccountedFor);
        }
    }

    /**
     * The primary save itself. The caller holds {@link #walletInstallLock} and
     * has already waited for the deferred load, outside the lock.
     */
    @VisibleForTesting
    void saveWalletLocked(final boolean backupAccountedFor) {
        try {
            protobufSerializeWallet(wallet, backupAccountedFor);
        } catch (final IOException x) {
            throw new RuntimeException(x);
        }
    }

    void persistRecoveredWallet(final Wallet recoveredWallet) throws IOException {
        recoveredWalletPersistencePending = true;
        // Before the save: once the primary exists, a later launch loads it as
        // an ordinary wallet and only this marker says its reset is still owed.
        RecoveryResetState.INSTANCE.arm(walletFile.getParentFile());
        // The wallet was read FROM the key backup, so the backup already
        // holds it: no replacement backup is owed. Arming here would also make
        // the next launch refuse this same backup if the primary failed again.
        protobufSerializeWallet(recoveredWallet, true);
        recoveredWalletPersistencePending = false;
    }

    /**
     * A backup-recovered wallet still owes its blockchain reset; see
     * {@link RecoveryResetState}. Also true when the marker cannot be
     * inspected (fail closed): only a marker confirmed absent lets the load
     * skip the in-process reset and the blockchain service open its stores.
     * Never throws.
     */
    public boolean isRecoveryResetPending() {
        return RecoveryResetState.INSTANCE.isPending(walletFile.getParentFile());
    }

    /** @return the number of owed resets whose database clear has failed so far. */
    public int recordRecoveryResetFailure() {
        return RecoveryResetState.INSTANCE.recordFailedAttempt(walletFile.getParentFile());
    }

    /**
     * Called by the blockchain service once the owed reset has run.
     *
     * @return whether the marker is now confirmed absent; false, including
     *   when its absence cannot be established, means the reset is still owed.
     */
    public boolean markRecoveryResetComplete() {
        return RecoveryResetState.INSTANCE.complete(walletFile.getParentFile());
    }

    /**
     * Saves {@code wallet} as the primary and commits it.
     *
     * The FIRST save of a wallet that is not yet the committed one (a
     * replacement {@link #setWallet} installed) puts its primary beside the
     * previous wallet's key backup. Unless the caller has already accounted
     * for that ({@code backupAccountedFor}: setup armed the marker itself, or
     * the wallet was recovered from the backup), the replacement's backup is
     * recorded as owed BEFORE the primary is written, so a death before setup
     * writes the backup leaves startup maintenance an obligation to repair it,
     * and a later primary-load failure refuses the previous wallet's backup
     * (review, PR #1576: PIN recovery's setWallet() followed by the blockchain
     * service's shutdown save). If the marker cannot be written, nothing is
     * saved or committed. The marker is left for setup, whose own generation
     * supersedes it, or for the next startup's maintenance.
     *
     * dashj's autosave writes the primary without passing here, but only for
     * a wallet afterLoadWallet() armed it for: a loaded one (committed by the
     * load) or a replacement after setup committed it. A replacement gets no
     * autosave while it is uncommitted.
     *
     * @throws IOException when the marker or the primary could not be written.
     */
    private void protobufSerializeWallet(final Wallet wallet, final boolean backupAccountedFor) throws IOException {
        if (!backupAccountedFor) {
            armBackupReplacementIfUncommitted(wallet);
        }
        final Stopwatch watch = Stopwatch.createStarted();
        // Only saves of the loaded wallet are reported to WalletSaveTracker;
        // a replacement wallet's save says nothing about the loaded one.
        final boolean trackSave = wallet == this.wallet;
        final long saveSeq = trackSave ? WalletSaveTracker.APP.saveStarting() : 0L;
        wallet.saveToFile(walletFile);
        if (trackSave) {
            WalletSaveTracker.APP.saveCompleted(saveSeq);
        }
        watch.stop();
        markWalletCommitted(wallet);

        log.info("wallet saved to: '{}', took {}", walletFile, watch);
    }

    /**
     * Arms the backup-replacement marker when {@code wallet} is not the
     * committed one. Decided and armed under the {@link AtomicFileWriter}
     * lock, like every change of {@link #committedWallet}; an already
     * committed wallet arms nothing.
     */
    private void armBackupReplacementIfUncommitted(final Wallet wallet) throws IOException {
        final IOException[] failure = new IOException[1];
        AtomicFileWriter.runExclusive(() -> {
            if (committedWallet == wallet) {
                return;
            }
            log.info("first primary save of a replacement wallet — recording that its key backup is owed");
            try {
                BackupReplacementState.INSTANCE.arm(walletFile.getParentFile());
            } catch (final IOException x) {
                failure[0] = x;
            }
        });
        if (failure[0] != null) {
            throw new IOException("the replacement wallet's backup obligation could not be recorded — "
                    + "its primary is not saved", failure[0]);
        }
    }

    /** Records that {@code savedWallet} is the wallet the primary now holds; see {@link #committedWallet}. */
    private void markWalletCommitted(final Wallet savedWallet) {
        AtomicFileWriter.runExclusive(() -> committedWallet = savedWallet);
    }

    /** Whether {@code candidate} is both the app's wallet and the one its primary holds. Under the backup-write lock. */
    private boolean isCurrentCommittedWallet(final Wallet candidate) {
        final boolean[] current = new boolean[1];
        AtomicFileWriter.runExclusive(() -> current[0] = candidate != null
                && wallet == candidate && committedWallet == candidate);
        return current[0];
    }

    /**
     * A key backup refused because the wallet it was built from is no longer
     * the app's, or its primary is not on disk (a replacement installed but
     * not yet saved). Nothing was written.
     */
    static final class UncommittedWalletBackupException extends IOException {
        UncommittedWalletBackupException(final String message) {
            super(message);
        }
    }

    /**
     * Startup maintenance: make sure there is a key backup, and that it is
     * this wallet's. A replacement whose backup write was cut short left the
     * previous wallet's backup in place with its {@link BackupReplacementState}
     * marker still on disk; the backup is rewritten from the loaded wallet and
     * only then is the marker removed. Nothing is read or written when the
     * backup exists and the marker is confirmed absent.
     *
     * Bound to {@code loadedWallet}, the wallet the load parsed from the
     * primary (or saved there): the backup is built from it, published only
     * while it is still the app's wallet AND the committed one, and the
     * marker is cleared only under the same check. Onboarding can install a
     * replacement before or while this runs; until that replacement's primary
     * is saved, neither wallet's backup is published here, and the marker
     * stays for setup or the next startup (review, PR #1576).
     *
     * The marker's generation is read when the repair is decided, and only
     * that generation is cleared afterwards: a replacement armed while this
     * repair is publishing keeps its obligation until its own backup is
     * published.
     *
     * @throws IOException when the rewrite failed; the marker then stays.
     */
    void maintainKeyBackup(final Wallet loadedWallet) throws IOException {
        final File markerDir = walletFile.getParentFile();
        final BackupReplacementState.Generation owed = BackupReplacementState.INSTANCE.observe(markerDir);
        final boolean replacementOwed = owed != null;
        if (!replacementOwed && getFileStreamPath(Constants.Files.WALLET_KEY_BACKUP_PROTOBUF).exists()) {
            return;
        }
        // Cheap check first: a replacement already installed means the loaded
        // wallet's huge proto need not be built at all.
        if (!isCurrentCommittedWallet(loadedWallet)) {
            log.warn("startup key-backup maintenance skipped: the loaded wallet was replaced (or is not the one "
                    + "on disk) before its backup was written{}", replacementOwed ? "; the marker stays" : "");
            return;
        }
        if (replacementOwed) {
            log.warn("a replacement wallet's key backup is still owed — rewriting it");
        }
        try {
            writeWalletBackup(loadedWallet);
        } catch (final UncommittedWalletBackupException x) {
            log.warn("startup key-backup maintenance not published: {}{}", x.getMessage(),
                    replacementOwed ? "; the marker stays" : "");
            return;
        }
        if (owed != null) {
            final boolean[] completed = new boolean[1];
            AtomicFileWriter.runExclusive(() -> {
                // Same lock as setWallet() and the primary commit: the backup
                // just published is the current, saved wallet's, or nothing
                // is acknowledged. complete() itself still requires the
                // observed generation.
                if (isCurrentCommittedWallet(loadedWallet)) {
                    completed[0] = true;
                    BackupReplacementState.INSTANCE.complete(markerDir, owed);
                }
            });
            if (!completed[0]) {
                log.warn("the loaded wallet was replaced after its backup was rewritten — the replacement "
                        + "marker stays for the replacement's own backup");
            }
        }
    }

    public void backupWallet() {
        try {
            writeWalletBackup();
        } catch (final IOException x) {
            log.error("problem writing wallet backup", x);
        }
    }

    /** Backs up the app's current wallet; refused unless it is the committed one. */
    void writeWalletBackup() throws IOException {
        awaitDeferredWalletLoadForMutation();
        writeWalletBackup(wallet);
    }

    /**
     * Backs up {@code backedUpWallet}. Published only if, at publish time, it
     * is still the app's wallet and the one its primary holds.
     *
     * @throws UncommittedWalletBackupException when it is not; nothing is written.
     */
    void writeWalletBackup(final Wallet backedUpWallet) throws IOException {
        awaitDeferredWalletLoadForMutation();
        final Stopwatch watch = Stopwatch.createStarted();
        if (backedUpWallet == null) {
            throw new IOException("no wallet to back up");
        }
        final Protos.Wallet.Builder builder = new WalletProtobufSerializer().walletToProto(backedUpWallet).toBuilder();

        // strip redundant
        builder.clearTransaction();
        builder.clearLastSeenBlockHash();
        builder.setLastSeenBlockHeight(-1);
        builder.clearLastSeenBlockTimeSecs();
        writeKeyBackupProto(backedUpWallet, builder.build());
        watch.stop();
        log.info("wallet backed up to: '{}', took {}", Constants.Files.WALLET_KEY_BACKUP_PROTOBUF, watch);
    }

    /**
     * Publishes {@code walletProto}, built from {@code backedUpWallet}, as the
     * key backup — unless a Reset Wallet has begun since, or
     * {@code backedUpWallet} is no longer the app's committed wallet. The
     * checks and the write run under the {@link AtomicFileWriter} lock, which
     * {@link #detachWalletForWipe} also takes to drop the wallet, and
     * {@link #setWallet} and the primary save take to change it: a write
     * already in flight finishes before the wipe destroys anything, and none
     * starts once the wipe marker is set or the wallet it was built from is
     * no longer the app's. The startup maintenance thread (which can still be
     * walking a huge wallet's spam cleanup when the user resets) and the UI's
     * {@link #backupWallet()} would otherwise write the wiped wallet's keys
     * back after destruction deleted them.
     *
     * The committed check keeps an installed-but-unsaved replacement out of
     * the backup: the backup is the recovery input when the primary fails to
     * load, so it must never hold a wallet the primary does not.
     *
     * @throws IOException when the write failed, or was refused because of a wipe;
     *   {@link UncommittedWalletBackupException} when refused for an uncommitted wallet.
     */
    @VisibleForTesting
    void writeKeyBackupProto(final Wallet backedUpWallet, final Protos.Wallet walletProto) throws IOException {
        final IOException[] failure = new IOException[1];
        AtomicFileWriter.runExclusive(() -> {
            // Any marker blocks the write, an unverified one included: it may be
            // a wipe that already destroyed data.
            if (WalletWipeState.INSTANCE.inspect(getFilesDir(), getNoBackupFilesDir())
                    != WalletWipeState.State.NONE) {
                failure[0] = new IOException("a Reset Wallet has begun — the wallet's key backup is not written");
                return;
            }
            if (wallet != backedUpWallet) {
                failure[0] = new UncommittedWalletBackupException(
                        "the wallet was replaced — its key backup is not written");
                return;
            }
            if (committedWallet != backedUpWallet) {
                failure[0] = new UncommittedWalletBackupException(
                        "the wallet's primary is not saved yet — its key backup is not written");
                return;
            }
            try {
                // Write atomically (temp -> fsync -> rename). This backup is the ONLY fallback
                // loadWalletFromProtobuf() has when the primary wallet fails to parse, and dashj keeps no
                // backup of its own. Writing it in place (the previous behaviour) meant a kill mid-write
                // left a TRUNCATED backup, so a later primary-wallet failure would hit
                // restoreWalletFromBackup() -> Error("cannot read backup") thrown straight out of
                // Application.onCreate — an unrecoverable crash-loop with both copies unusable.
                // dashj already writes the primary wallet this way (Wallet.saveToFile temp+rename).
                AtomicFileWriter.write(this, Constants.Files.WALLET_KEY_BACKUP_PROTOBUF, walletProto::writeTo);
            } catch (final IOException x) {
                failure[0] = x;
            }
        });
        if (failure[0] != null) {
            throw failure[0];
        }
    }

    /**
     * Removes obsolete backups and abandoned temps. Runs exclusively of every
     * {@link AtomicFileWriter} write (the key backup's), so an in-flight
     * {@code key-backup-protobuf.tmp} is never swept from under its writer;
     * any such temp this sees was abandoned by a dead process.
     */
    @VisibleForTesting
    void cleanupFiles() {
        AtomicFileWriter.runExclusive(() -> {
            for (final String filename : fileList()) {
                if (filename.startsWith(Constants.Files.WALLET_KEY_BACKUP_BASE58)
                        || filename.startsWith(Constants.Files.WALLET_KEY_BACKUP_PROTOBUF + '.')
                        || filename.endsWith(".tmp")) {
                    final File file = new File(getFilesDir(), filename);
                    log.info("removing obsolete file: '{}'", file);
                    file.delete();
                }
            }
        });
    }

    // CrowdNode was removed: drop its preferences, DataStore file and any pending sign-up work
    private void removeCrowdNodeData() {
        final boolean hadPrefs = config.removeObsoleteCrowdNodePrefs();
        final File dataStore = new File(new File(getFilesDir(), Constants.Files.DATASTORE_PREFS_DIRECTORY),
                "crowdnode.preferences_pb");
        final boolean hadDataStore = dataStore.delete();

        if (hadPrefs || hadDataStore) {
            log.info("removing obsolete CrowdNode data");
            WorkManager.getInstance(this).cancelUniqueWork("CrowdNode.WORK");
        }
    }

    /**
     * The Kotlin SDK's {@code WalletStorage} DataStore
     * ({@code org.dashfoundation.wallet.secrets}).
     */
    @VisibleForTesting
    static final String SDK_SECRETS_DATASTORE_FILE = "org.dashfoundation.wallet.secrets.preferences_pb";

    /**
     * Datastore files {@link #clearDatastorePrefFiles} leaves to a later wipe step.
     *
     * <p>{@link #SDK_SECRETS_DATASTORE_FILE} is SDK-owned and a LIVE instance
     * the SDK holds for the whole process, so deleting it out-of-band is
     * exactly the cache/disk split described on {@link #clearDatastorePrefFiles}.
     * It also holds the DEVICE-scoped false-locked Keystore defect record
     * ({@code MASTER_LOCK_DEFECT_KEY}): dropping it made every new wallet on an
     * affected device (HONOR/MagicOS) re-hit the lock-bound signing refusal on
     * its first identity registration (MO-1023). It is NOT exempt from the
     * wipe: {@code WalletApplicationExt.destroyWalletData} disposes of it AFTER
     * the SDK wallet-removal cascade, through
     * {@link de.schildbach.wallet.service.platform.sdk.SdkWalletSecretsEraser}
     * — kept only when no wallet secret is verified to remain, otherwise
     * erased through the live instance, or by
     * {@link #deleteSdkSecretsDatastoreFile} when no instance can be opened.
     */
    private static final Set<String> DATASTORE_FILES_KEPT_ON_WIPE =
            Collections.singleton(SDK_SECRETS_DATASTORE_FILE);

    /**
     * File-delete only the datastore files with no live DataStore instance
     * (configs never instantiated this process have no in-memory cache, so raw
     * deletion is safe for them). The caller must already have cleared the
     * LIVE instances through their API and pass their file names in
     * {@code apiCleared}: deleting a live DataStore's file out-of-band leaves
     * its in-memory cache populated while disk is empty (observed live as the
     * debug SDK flags never reseeding after a Reset Wallet, and datastore files
     * recreated with a random subset of keys).
     *
     * <p>Files in {@link #DATASTORE_FILES_KEPT_ON_WIPE} are not touched here:
     * they are owned by a library that keeps its own live instance, and the
     * wipe erases them in a dedicated step after that library's own cleanup.
     */
    public void clearDatastorePrefFiles(@NonNull Set<String> apiCleared) {
        final List<String> fileDeleted = new ArrayList<>();
        final List<String> fileKept = new ArrayList<>();
        final File folder = new File(getFilesDir(), Constants.Files.DATASTORE_PREFS_DIRECTORY);

        if (folder.isDirectory()) {
            final File[] files = folder.listFiles();

            if (files != null) {
                for (File file : files) {
                    if (DATASTORE_FILES_KEPT_ON_WIPE.contains(file.getName())
                            // This scoped authorization/replay audit must survive same-seed recovery.
                            || de.schildbach.wallet.ui.more.connections.DashConnectConfig.AUDIT_FILE_NAME.equals(file.getName())) {
                        fileKept.add(file.getName());
                    } else if (!apiCleared.contains(file.getName())) {
                        if (file.delete()) {
                            fileDeleted.add(file.getName());
                        } else {
                            log.warn("failed to delete datastore preferences file: '{}'", file.getName());
                        }
                    }
                }
            }
        }

        log.info("datastore preferences cleared; api-cleared: {}, file-deleted: {}, deferred (library-owned): {}",
                apiCleared, fileDeleted, fileKept);
    }

    /**
     * Last-resort erase of {@link #SDK_SECRETS_DATASTORE_FILE}, for when no
     * SDK store instance can be opened (the pre-MO-1023 behaviour).
     *
     * @return true only when the file is confirmed absent afterwards.
     */
    boolean deleteSdkSecretsDatastoreFile() {
        final File file = new File(new File(getFilesDir(), Constants.Files.DATASTORE_PREFS_DIRECTORY),
                SDK_SECRETS_DATASTORE_FILE);
        try {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
        } catch (final SecurityException x) {
            log.warn("could not delete the SDK secrets datastore file", x);
            return false;
        }
    }

    private void clearWebCookies() {
        CookieManager.getInstance().removeAllCookies(null);
        CookieManager.getInstance().flush();
    }

    public void startBlockchainService(final boolean cancelCoinsReceived) {
        // hack for Android P bug https://issuetracker.google.com/issues/113122354
        ActivityManager activityManager = (ActivityManager) getApplicationContext().getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> runningAppProcesses = activityManager != null ? activityManager.getRunningAppProcesses() : null;
        if (runningAppProcesses != null) {
            int importance = runningAppProcesses.get(0).importance;
            if (importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                if (wallet == null) {
                    // The environment was never initialized in this process (no wallet file at
                    // startup), so blockchainServiceIntent may still be null and the service has
                    // no wallet to work with anyway.
                    log.warn("wallet does not exist, not starting blockchain service");
                    return;
                }
                if (cancelCoinsReceived) {
                    Intent blockchainServiceCancelCoinsReceivedIntent = new Intent(BlockchainService.ACTION_CANCEL_COINS_RECEIVED, null,
                            this, BlockchainServiceImpl.class);
                    startService(blockchainServiceCancelCoinsReceivedIntent);
                } else {
                    startService(getBlockchainServiceIntent());
                }
            }
        }
    }

    /**
     * Start the blockchain service after an app UPGRADE, bypassing the
     * process-importance guard in {@link #startBlockchainService(boolean)}.
     *
     * WHY THIS EXISTS. That guard only calls {@code startService} when the
     * process importance is at or better than {@code IMPORTANCE_FOREGROUND};
     * it is an old workaround for an Android P bug
     * (issuetracker.google.com/issues/113122354). A process started for the
     * {@code MY_PACKAGE_REPLACED} broadcast sits at receiver importance, well
     * below that, so the call is a silent no-op. Measured on the 2026-09-16
     * emulator upgrade test: the receiver fired, {@code startBlockchainService}
     * did nothing, no foreground service ever started, and the SDK L1 engine
     * — which since the §10.4 change only starts from the foreground service —
     * never scanned a single block. Nothing would have started it for up to
     * 18 hours, when the daily fallback alarm was due.
     *
     * {@code MY_PACKAGE_REPLACED} is one of the documented exemptions to the
     * Android 12+ background foreground-service-start restrictions, so a
     * {@code startForegroundService} from here is allowed; the service
     * promotes itself immediately via the {@code START_AS_FOREGROUND_EXTRA}
     * promise it already honors. If the platform refuses anyway, fall back to
     * the same delayed AlarmManager start that the boot path uses on
     * Android 15+, where an alarm-driven start is exempt.
     *
     * @return true when the start was issued directly, false when it was
     *         deferred to the alarm.
     */
    public boolean startBlockchainServiceAfterUpgrade() {
        final Intent serviceIntent = new Intent(this, BlockchainServiceImpl.class);
        serviceIntent.putExtra(BlockchainServiceImpl.START_AS_FOREGROUND_EXTRA, true);
        try {
            androidx.core.content.ContextCompat.startForegroundService(this, serviceIntent);
            log.info("blockchain service started as a foreground service after the package replacement");
            return true;
        } catch (final Throwable t) {
            log.warn("could not start the blockchain service directly after the package replacement; "
                    + "deferring to the alarm-driven start", t);
            return false;
        }
    }

    @Deprecated(message = "not used")
    public void stopBlockchainService() {
        stopService(getBlockchainServiceIntent());
    }

    /**
     * {@link #blockchainServiceIntent} is only assigned by {@link #initEnvironment()}, which does
     * not run when the app starts without a wallet file. Build it on demand so that callers can
     * never pass null to startService()/stopService().
     */
    private Intent getBlockchainServiceIntent() {
        if (blockchainServiceIntent == null) {
            blockchainServiceIntent = new Intent(this, BlockchainServiceImpl.class);
        }
        return blockchainServiceIntent;
    }

    /**
     * DIAGNOSTIC (Tools "dashj sync" toggle): bounce the blockchain service so
     * it runs a fresh onCreate and re-resolves the Phase 5d engine-start gate
     * ({@code dashjEngineMayStart}) against the new
     * {@code DASHJ_SYNC_DIAGNOSTIC} value — starting the dashj peergroup when
     * the diagnostic is turned on, or re-holding it when turned off. Stops then
     * (after a short delay for the teardown to settle) starts the service.
     */
    public void restartBlockchainService() {
        stopService(blockchainServiceIntent);
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> startBlockchainService(false), 1500);
    }

    public void resetBlockchainState() {
        blockchainStateDataProvider.resetBlockchainState();
    }

    public void resetBlockchain() {
        awaitDeferredWalletLoadForMutation();
        resetBlockchainInProcess();
        Intent blockchainServiceResetBlockchainIntent = new Intent(BlockchainService.ACTION_RESET_BLOCKCHAIN, null, this,
                BlockchainServiceImpl.class);
        startService(blockchainServiceResetBlockchainIntent);
    }

    /**
     * The half of {@link #resetBlockchain()} that needs no blockchain service.
     * Also called from inside the wallet load (on its worker in a background
     * start), so it must not wait for that load.
     */
    void resetBlockchainInProcess() {
        // reset the extensions
        if (wallet != null && authenticationGroupExtension != null) {
            authenticationGroupExtension.reset();
        }
        // Clear the in-memory pre-built rows immediately so that the new Activity
        // launched by the caller does not display stale cached transaction data.
        txDisplayCacheService.clearInMemoryCache();
        // implicitly stops blockchain service
        resetBlockchainState();
    }

    private void resetBlockchainSyncProgress() {
        blockchainStateDataProvider.resetBlockchainSyncProgress();
    }

    @Deprecated(message = "not used")
    public void replaceWallet(final Wallet newWallet) {
        resetBlockchain();
        if (wallet != null) {
            wallet.shutdownAutosaveAndWait();
        }

        wallet = newWallet;
        config.maybeIncrementBestChainHeightEver(newWallet.getLastBlockSeenHeight());
        afterLoadWallet();

        final Intent broadcast = new Intent(ACTION_WALLET_REFERENCE_CHANGED);
        broadcast.setPackage(getPackageName());
        LocalBroadcastManager.getInstance(this).sendBroadcast(broadcast);
    }

    @Override
    public void processDirectTransaction(@NonNull final Transaction tx) throws VerificationException {
        awaitDeferredWalletLoadForMutation();
        if (wallet.isTransactionRelevant(tx)) {
            wallet.receivePending(tx, null);
            broadcastTransaction(tx);
        }
    }

    public void broadcastTransaction(final Transaction tx) {
        final Intent intent = new Intent(BlockchainService.ACTION_BROADCAST_TRANSACTION, null, this,
                BlockchainServiceImpl.class);
        intent.putExtra(BlockchainService.ACTION_BROADCAST_TRANSACTION_HASH, tx.getTxId().getBytes());
        startService(intent);
    }
    public boolean isLowRamDevice() {
        if (activityManager == null)
            return false;

        return activityManager.isLowRamDevice();
    }

    public int maxConnectedPeers() {
        return isLowRamDevice() ? 4 : 6;
    }

    public static void scheduleStartBlockchainService(final Context context) {
        scheduleStartBlockchainService(context, false);
    }

    /**
     * Retires BOTH alarms that can start the blockchain service: the periodic
     * one this class arms and the replay restart alarm the service arms for an
     * interrupted replay. Called by the wallet wipe, after which neither has a
     * wallet to start the service for.
     */
    public void cancelScheduledStartBlockchainService() {
        scheduleStartBlockchainService(this, true);
    }

    @SuppressLint({"NewApi", "WrongConstant"})
    public static void scheduleStartBlockchainService(final Context context, Boolean cancelOnly) {
        final Configuration config = new Configuration(PreferenceManager.getDefaultSharedPreferences(context));
        final long lastUsedAgo = config.getLastUsedAgo();

        // apply some backoff
        final long alarmInterval = PeriodicAlarmTier.intervalMs(lastUsedAgo);

        final long alarmIntervalMinutes = TimeUnit.MILLISECONDS.toMinutes(alarmInterval);

        log.info("last used {} minutes ago, rescheduling blockchain sync in roughly {} minutes",
                lastUsedAgo / DateUtils.MINUTE_IN_MILLIS, alarmInterval / DateUtils.MINUTE_IN_MILLIS);

        final AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        PendingIntent alarmIntent;

        Intent serviceIntent = new Intent(context, BlockchainServiceImpl.class);
        // ALARM-DIAG (see BlockchainServiceImpl.START_REASON_EXTRA and §28 of the
        // upgrade memory and sync plan): stamp the reason so a delivered start is
        // distinguishable from an app-opened one in a field log.
        serviceIntent.putExtra(BlockchainServiceImpl.START_REASON_EXTRA,
                PeriodicAlarmTier.startReason(alarmInterval));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            serviceIntent.putExtra(BlockchainServiceImpl.START_AS_FOREGROUND_EXTRA, true);
            alarmIntent = PendingIntent.getForegroundService(context,
                    BlockchainServiceImpl.ALARM_REQUEST_CODE_PERIODIC, serviceIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        } else {
            alarmIntent = PendingIntent.getService(context,
                    BlockchainServiceImpl.ALARM_REQUEST_CODE_PERIODIC, serviceIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        alarmManager.cancel(alarmIntent);
        if (cancelOnly) {
            // The replay restart alarm has its own identity (request code 1, see
            // below), so the cancel above leaves it standing — and, armed by an
            // interrupted replay, it would go on starting this service every 15
            // minutes against the wiped wallet (review, 2026-09-24).
            BlockchainServiceImpl.cancelReplayRestartAlarm(context, "wallet wipe");
        }

        // ALARM-DIAG. Both schedulers here use setInexactRepeating, and only EXACT
        // alarms are on Android's background FGS-start exemption list. The other
        // exemption that can apply is the user-granted battery-optimisation
        // whitelist — so record it, because every emulator used for testing turned
        // out to hold it, which is why §28 could not be settled in the lab.
        //
        // The two schedulers used to share ONE PendingIntent (same component,
        // same request code 0), so whichever ran last silently replaced the
        // other — observed on a test device as the daily alarm with an 18-hour
        // window standing where a 15-minute restart had just been armed. They
        // now carry distinct request codes
        // ([BlockchainServiceImpl.ALARM_REQUEST_CODE_PERIODIC] and
        // ..._RESTART), so both survive — and each is retired on its own terms:
        // the periodic one here, the restart one by the service's next teardown
        // with nothing to recover, both by the wallet wipe.
        String batteryExempt;
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
            batteryExempt = String.valueOf(pm.isIgnoringBatteryOptimizations(context.getPackageName()));
        } catch (final Throwable t) {
            batteryExempt = "unknown";
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.O || Build.VERSION.SDK_INT == Build.VERSION_CODES.O_MR1) {
            log.info("custom sync scheduling with JobScheduler for Android 8 and 8.1");
            JobScheduler jobScheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (cancelOnly) {
                jobScheduler.cancel(BLOCKCHAIN_SYNC_JOB_ID);
                return;
            }
            JobInfo pendingJob = jobScheduler.getPendingJob(BLOCKCHAIN_SYNC_JOB_ID);
            if (pendingJob == null || pendingJob.getIntervalMillis() != alarmInterval) {
                ComponentName jobService = new ComponentName(context, BlockchainSyncJobService.class);
                JobInfo jobInfo = new JobInfo.Builder(BLOCKCHAIN_SYNC_JOB_ID, jobService)
                        .setPeriodic(alarmInterval)
                        .setPersisted(true)
                        .build();
                int scheduleResult = jobScheduler.schedule(jobInfo);
                log.info("scheduling blockchain sync job with interval of {} minutes, result: {}", alarmIntervalMinutes, scheduleResult);
            } else {
                log.info("blockchain sync job already scheduled with interval of {} minutes", alarmIntervalMinutes);
            }
        } else if (!cancelOnly) {
            // workaround for no inexact set() before KitKat
            final long now = System.currentTimeMillis();
            // SR-06. The repeat interval was hardcoded INTERVAL_DAY while the
            // trigger time honoured `alarmInterval`, so the backoff chosen
            // above was computed and then discarded. That is not merely a
            // frequency question: setInexactRepeating's DELIVERY WINDOW scales
            // with the REPEAT interval, so an INTERVAL_DAY repeat gets an
            // 18-hour window and the alarm is not late, it is never delivered.
            // §32.5 forced one overdue on a battery-exempt device with deep
            // idle disabled and it still did not fire: count=0 with 17h54m of
            // remaining permission to defer.
            //
            // Passing the interval that was already chosen is therefore a
            // repair, not a policy change — the tiers (15 min just-used, 12 h
            // recent, 24 h idle) ARE the battery policy, and honouring them is
            // what implements it.
            alarmManager.setInexactRepeating(AlarmManager.RTC_WAKEUP, now + alarmInterval, alarmInterval,
                    alarmIntent);

            // Logged HERE, and only here, because this line carries a diagnostic contract: a
            // missing 'started by alarm' after it means the start was refused. Emitted before the
            // branch, cancelOnly and the Android 8/8.1 JobScheduler path — neither of which arms
            // an alarm at all — produced permanent false refusals in field logs, and its own text
            // matches a grep for the contract, which is how two "delivered" readings were misread.
            log.info("ALARM-DIAG armed reason=periodic-{}min firstFireInMinutes={} repeat={}min "
                            + "exact=false batteryOptimisationExempt={} - if no matching "
                            + "'started by alarm' line follows, the background FGS start was refused",
                    alarmIntervalMinutes, alarmIntervalMinutes, alarmIntervalMinutes, batteryExempt);
        }
    }

    /**
     * Removes all the data and restarts the app showing onboarding screen.
     *
     * Only starts the wipe: it records it, hands the UI over to onboarding and
     * asks the blockchain service to shut down. The destruction itself runs in
     * the service's teardown coroutine
     * ({@link WalletApplicationExt#finishWalletWipe}) and takes minutes on a
     * mainnet wallet, so callers get no completion callback — a callback that
     * outlives the screen it was created on is what crashed this path before
     * (Fragment.startActivity on a fragment detached two minutes earlier).
     *
     * @return false when the reset was refused (recovery required, or the wipe
     *     marker could not be confirmed): nothing was torn down and the UI was
     *     not handed off, so the caller must tell the user Reset Wallet failed.
     */
    public boolean triggerWipe() {
        if (WalletWipeState.INSTANCE.inspect(getFilesDir(), getNoBackupFilesDir())
                == WalletWipeState.State.RECOVERY_REQUIRED) {
            walletWipeRecoveryRequired = true;
            log.warn("refusing wallet wipe while recovery is required");
            return false;
        }
        log.info("Removing all the data and restarting the app.");
        if (!WalletApplicationExt.INSTANCE.beginWalletWipe(this)) {
            // Fail closed: no marker, no wipe. The wallet is untouched and the
            // UI was not handed off, so the caller reports the failure.
            log.error("Reset Wallet refused: the wipe could not be recorded");
            return false;
        }
        startService(new Intent(BlockchainService.ACTION_WIPE_WALLET, null, this, BlockchainServiceImpl.class));
        return true;
    }

    /** Called only after wipe destruction succeeds; retain recovery protection if the marker remains. */
    void markWalletWipeComplete() {
        // The wiped wallet's owed reset must not carry over to its replacement,
        // so its marker goes first: while the wipe marker stays, the next
        // launch re-runs the wipe and retries this delete.
        if (!RecoveryResetState.INSTANCE.complete(getFilesDir())) {
            log.warn("wipe destroyed the wallet but its recovery-reset marker remains — keeping the wipe marker");
            return;
        }
        WalletWipeState.INSTANCE.complete(getFilesDir());
        // Only a marker confirmed absent releases the recovered-wallet guard:
        // "not pending" also covers an unverified marker that complete() could
        // not remove, and that one still requires recovery.
        if (WalletWipeState.INSTANCE.inspect(getFilesDir(), getNoBackupFilesDir()) == WalletWipeState.State.NONE) {
            recoveredWalletPersistencePending = false;
        }
    }

    /**
     * Called once the wipe teardown has stopped, finished or not, and BEFORE
     * {@link #setWipeInProgress} drops the flag that onboarding re-routes on.
     * Any marker still on disk blocks a replacement wallet in this process: a
     * valid one means a relaunch must finish the wipe, and an unverified one
     * (e.g. a failed marker deletion that left it unreadable) requires manual
     * recovery. A new wallet created under either could be deleted by the
     * next launch.
     */
    void recordWalletWipeStopped() {
        WalletWipeState.State state = WalletWipeState.INSTANCE.inspect(getFilesDir(), getNoBackupFilesDir());
        walletWipeRecoveryRequired = state != WalletWipeState.State.NONE;
        if (walletWipeRecoveryRequired) {
            log.warn("Reset Wallet stopped with its marker on disk ({}) — staying degraded in this process", state);
        }
    }

    /** @see #wipeInProgress */
    @NonNull
    public StateFlow<Boolean> getWipeInProgress() {
        return wipeInProgress;
    }

    /** @see #wipeInProgress */
    public boolean isWipeInProgress() {
        return Boolean.TRUE.equals(wipeInProgress.getValue());
    }

    /** @see #wipeInProgress */
    public void setWipeInProgress(boolean inProgress) {
        wipeInProgress.setValue(inProgress);
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public void shutdownAndDeleteWallet() {
        awaitDeferredWalletLoadForMutation();
        if (walletFile.exists()) {
            // A wipe resumed at launch never loaded a wallet, so there may be
            // no autosave to shut down — the file still has to go.
            if (wallet != null) {
                wallet.shutdownAutosaveAndWait();
            }
            walletFile.delete();
        }
    }

    /**
     * Wipe phase 3: the in-memory wallet leaves the app, BEFORE the data
     * behind it is deleted. Nulling it last is what let the old wallet stay on
     * screen — balances, history, DashPay — for the whole two minutes its
     * databases were being destroyed.
     */
    public void detachWalletForWipe() {
        awaitDeferredWalletLoadForMutation();
        log.info("removing wallet from memory during wipe");
        // Under the backup-write lock: waits out a key backup write in flight
        // and refuses later ones (see writeKeyBackupProto), so none can put
        // this wallet's keys back after the wipe deletes them.
        AtomicFileWriter.runExclusive(() -> {
            wallet = null;
            committedWallet = null;
        });
        // Outside the lock above (a listener writes through AtomicFileWriter).
        reportWalletChangedToContactPayments();
        walletStateFlow.setValue(null);
        authenticationGroupExtension = null;
        if (walletBalanceObserver != null) {
            walletBalanceObserver.close();
            walletBalanceObserver = null;
        }
    }

    /**
     * The app's wallet was replaced or removed: a contact payment address that
     * only the previous wallet file recorded as passed must be re-established
     * on the new one ({@link PaidContactAddressStore#appWalletChanged}). Call
     * outside any {@link AtomicFileWriter} lock. Never throws — wallet setup,
     * recovery and wipe must not fail on it.
     */
    private void reportWalletChangedToContactPayments() {
        try {
            PaidContactAddressStore.appWalletChanged(getFilesDir());
        } catch (final Exception x) {
            log.warn("could not report the wallet change to the paid contact addresses", x);
        }
    }

    /** Wipe phase 4a: scheduled work, the wallet file and the app config. */
    public void destroyWalletFiles() {
        cancelScheduledStartBlockchainService();
        WorkManager.getInstance(this.getApplicationContext()).cancelAllWork();
        shutdownAndDeleteWallet();
        cleanupFiles();
        // The analytics opt-out is the user's privacy choice, not wallet state:
        // a reset must not silently turn collection back on (MO-1065). One commit,
        // so it survives a process death mid-reset.
        config.clearPreservingAnalytics();
    }

    /** Wipe phase 4c: the secrets and the last of the per-wallet preferences. */
    @SuppressWarnings("ResultOfMethodCallIgnored")
    public void destroyWalletSecrets() {
        clearWebCookies();
        PinRetryController.getInstance().clearPinFailPrefs();
        MnemonicCodeExt.clearWordlistPath(this);
        // TODO: get rid of a separate file for this pref
        getSharedPreferences(HistoryHeaderAdapter.PREFS_FILE_NAME, MODE_PRIVATE).edit().clear().apply();
        WorkManager.getInstance(this).pruneWork();
        try {
            SecurityGuard.getInstance().removeKeys();
        } catch (GeneralSecurityException | IOException e) {
            log.warn("error occurred when removing security keys", e);
        }

        File walletBackupFile = getFileStreamPath(Constants.Files.WALLET_KEY_BACKUP_PROTOBUF);
        if (walletBackupFile.exists()) {
            walletBackupFile.delete();
        }
        // The wiped wallet's owed backup goes with it. Left behind it would
        // only make the replacement's first startup rewrite its own backup.
        BackupReplacementState.INSTANCE.discard(getFilesDir());
    }

    /**
     * Wipe phase 4, last step: the wipe is complete only once BOTH persistent
     * wallet sources are confirmed gone. Either one surviving would bring the
     * wiped wallet back: a primary loads as the user's wallet, and a key
     * backup alone makes the next cold launch recover from it and save it as
     * the primary again. Retries each delete (the earlier ones ignore their
     * result), then confirms the absence without following links, since
     * {@code File.exists()} also answers false when it cannot tell.
     *
     * @throws IOException when either source may still be on disk. The wipe
     *   marker then stays, this process stays degraded
     *   ({@link #recordWalletWipeStopped}), and the next launch re-runs the
     *   wipe before it ever considers recovering a wallet.
     */
    void confirmWalletSourcesDestroyed() throws IOException {
        final List<File> remaining = new ArrayList<>();
        for (final File source : new File[] {
                walletFile, getFileStreamPath(Constants.Files.WALLET_KEY_BACKUP_PROTOBUF) }) {
            try {
                //noinspection ResultOfMethodCallIgnored
                source.delete();
            } catch (final SecurityException x) {
                log.warn("could not delete wallet source {} during wipe", source, x);
            }
            boolean absent;
            try {
                absent = Files.notExists(source.toPath(), LinkOption.NOFOLLOW_LINKS);
            } catch (final SecurityException x) {
                absent = false;
            }
            if (!absent) {
                remaining.add(source);
            }
        }
        if (!remaining.isEmpty()) {
            throw new IOException("wipe could not confirm these wallet files are gone: " + remaining);
        }
    }

    /** The wipe listeners, for the coroutine that awaits them. */
    @NonNull
    public List<Function1<? super Continuation<? super Unit>, ?>> getWipeListeners() {
        return new ArrayList<>(wipeListeners);
    }

    public AnalyticsService getAnalyticsService() {
        return analyticsService;
    }

    @NonNull
    @Override
    public androidx.work.Configuration getWorkManagerConfiguration() {
        return new androidx.work.Configuration.Builder()
                .setWorkerFactory(workerFactory)
                // INFO, not VERBOSE: WorkManager logs under its own scheduler
                // lock (GreedyScheduler.schedule), and a logcat write that
                // stalls under load holds that lock across the main thread's
                // next schedule() call — the "No response to onStartJob" ANR
                // seen on 2026-09-25 (wallet-snapshots/2026-09-25-topple-int23-run2-relaunch).
                .setMinimumLoggingLevel(Log.INFO)
                .build();
    }

    @Deprecated(message = "Inject instead")
    public static WalletApplication getInstance() {
        return instance;
    }

    public AutoLogout getAutoLogout() {
        return autoLogout;
    }

    @Override
    public void resetAutoLogoutTimer() {
        autoLogout.resetTimerIfActive();
    }

    @Override
    public void startAutoLogoutTimer() {
        if (!autoLogout.isTimerActive()) {
            autoLogout.startTimer();
        }
    }

    @Override
    public void stopAutoLogoutTimer() {
        autoLogout.stopTimer();
    }

    /**
     * The cutover overlay behind {@link #currentReceiveAddress()} and
     * {@link #freshReceiveAddress()}: the ENGINE's next unused BIP-44 external
     * address, or null to keep the dashj answer.
     *
     * <p>Post-cutover the dashj wallet is HELD — it never sees a block, so its
     * receive key chain's pointer stays wherever the restore left it (index 0 on
     * a fresh restore) and both methods below served an address the chain had
     * already paid (SR-03 / D-003). The engine's pointer comes from the SPV
     * scan's used-set, so it skips that range. See
     * {@code CutoverUiDataService.sdkReceiveAddressOrNull} for why this is the
     * cached engine value rather than a live FFI read, and
     * {@link #currentReceiveAddressLive()} for the off-main callers that want
     * the live one.
     */
    @Nullable
    private Address sdkReceiveAddressOrNull() {
        if (cutoverUiDataService == null) {
            return null;
        }
        return toDashjAddressOrNull(cutoverUiDataService.sdkReceiveAddressOrNull());
    }

    /**
     * Parse a base58 address the SDK produced into the dashj type, or null when
     * it is absent or unparseable. A malformed engine address must degrade to
     * the dashj fallback, never throw out of a receive-address read.
     */
    @Nullable
    private Address toDashjAddressOrNull(@Nullable final String base58) {
        if (base58 == null) {
            return null;
        }
        try {
            return Address.fromBase58(getNetworkParameters(), base58);
        } catch (final Exception x) {
            log.warn("engine receive address {} is not valid on {}; keeping dashj",
                    base58, getNetworkParameters().getId(), x);
            return null;
        }
    }

    @NotNull
    @Override
    public Address currentReceiveAddress() {
        // Engine first: it needs no dashj wallet, so post-cutover this answers
        // without waiting on a deferred load it will never use. Only the dashj
        // fallback needs awaitDeferredWalletLoad() (#1585).
        final Address sdkAddress = sdkReceiveAddressOrNull();
        if (sdkAddress != null) {
            return sdkAddress;
        }
        awaitDeferredWalletLoad();
        return wallet.currentReceiveAddress();
    }

    /**
     * Post-cutover this returns the ENGINE's next unused receive address too —
     * the engine exposes no per-invoice issuing marker
     * ({@code core_wallet_next_receive_address} is idempotent and answers from
     * the used-set), so "fresh" and "current" coincide until a payment lands and
     * moves the pointer. That is a deliberate narrowing of dashj's per-call
     * handout, and it is the correct trade here: dashj's post-cutover "fresh"
     * walked forward from a frozen index-0 base and handed out addresses the
     * chain had ALREADY paid, which is worse on both counts this method exists
     * for (correctness and reuse).
     *
     * <p>It also no longer forces dashj's synchronous full-wallet save on this
     * path (~1.2s at 215 DashPay friend chains), because no dashj key is issued.
     */
    @NotNull
    @Override
    public Address freshReceiveAddress() {
        final Address sdkAddress = sdkReceiveAddressOrNull();
        if (sdkAddress != null) {
            return sdkAddress;
        }
        awaitDeferredWalletLoad();
        return wallet.freshReceiveAddress();
    }

    /**
     * A LIVE engine read of the next unused receive address, bypassing the cache
     * {@link #sdkReceiveAddressOrNull()} serves, or null when the engine has no
     * answer.
     *
     * <p>Null means: pre-cutover, rolled back, the SDK is not up, or the latest
     * engine read did not answer — on a warm cache as much as on a cold one.
     * The SDK still HOLDS the last known address for the cached accessor
     * {@link #sdkReceiveAddressOrNull()}, whose only alternative is the frozen
     * dashj pointer; but a held value is not a revalidation, and handing one
     * back here let {@link #decideLiveReceiveAddress} accept it as though it
     * were, so the fail-closed path below was never reached and an already-paid
     * QR stayed on the Receive screen.
     * It is also null when the binding CHANGED while the read was blocked (a
     * rollback, or Reset Wallet wiping the wallet in place): that answer belongs
     * to a wallet that is no longer current, and serving it would advertise an
     * erased wallet's address. See {@code CutoverUiDataService
     * .sdkReceiveAddressLiveBlockingOrNull}.
     *
     * <p>BLOCKS on the SDK FFI — it takes the engine's wallet-manager write
     * lock — so both public callers below are contracted off-main.
     */
    @Nullable
    private Address liveSdkReceiveAddressOrNull() {
        if (cutoverUiDataService == null) {
            return null;
        }
        return toDashjAddressOrNull(cutoverUiDataService.sdkReceiveAddressLiveBlockingOrNull());
    }

    /**
     * {@link #currentReceiveAddress()} with a LIVE engine read instead of the
     * cached one — for callers already off the main thread that want the
     * engine's answer as of this instant (the Receive screen and the QR it
     * shows, the exchange-integration deposit addresses). NOT a self-transfer
     * destination: those must never be paid to an advertised address — see
     * {@link #unadvertisedDestinationLive()}.
     *
     * <p><b>FAILS CLOSED after cutover.</b> There is no safe fallback on that
     * side: the dashj chain is HELD, so its "current" pointer is frozen wherever
     * the restore left it — the already-paid address SR-03 is about — and
     * {@link #currentReceiveAddress()} would serve exactly that once the cache is
     * cold. Documenting the hazard was not enough, because the Receive UI, the
     * URI/BIP70 handlers and the integration deposit paths would still advertise
     * it. So post-cutover this throws {@link ReceiveAddressUnavailableException}
     * and callers surface a retry.
     *
     * <p>The underlying read first waits briefly for the engine to bind, so the
     * common initialization window resolves into a short wait rather than a
     * failure; the throw is for genuinely unavailable states.
     *
     * <p>Pre-cutover it returns the dashj answer unchanged.
     *
     * <p>BLOCKS: off-main callers only. See {@code WalletData.currentReceiveAddressLive}.
     */
    @NotNull
    @Override
    public Address currentReceiveAddressLive() {
        // Ownership is consulted AFTER the SDK read (and only if it came back
        // empty), so a cutover committing during the read is honoured rather
        // than raced, and the happy path never pays for it.
        return decideLiveReceiveAddress(
                liveSdkReceiveAddressOrNull(), this::cutoverOwnershipCommitted, "current",
                this::currentReceiveAddress);
    }

    /**
     * Whether the cutover is COMMITTED, i.e. whether the ENGINE owns the key
     * chain — the question the refusal below has to ask.
     *
     * <p>NOT {@code isCutoverActive()}. That is the SDK pipeline's own flag, and
     * on startup with a persisted CUT_OVER state it is false until the pipeline
     * has bound and published. A receive or integration request landing in that
     * window got null from the SDK, sailed through a refusal keyed on the flag,
     * and fell through to the HELD dashj wallet's frozen — already-paid —
     * address: SR-03 itself, with the fail-closed change in place. See
     * {@code CutoverUiDataService.cutoverOwnershipCommittedBlocking}, which
     * answers from the persisted state and fails closed when it cannot.
     *
     * <p>BLOCKS (a DataStore read) in the window before that state has been
     * observed; every caller is already contracted off-main.
     */
    private boolean cutoverOwnershipCommitted() {
        return cutoverUiDataService != null && cutoverUiDataService.cutoverOwnershipCommittedBlocking();
    }

    /**
     * The live-receive decision behind {@link #currentReceiveAddressLive()} and
     * {@link #freshReceiveAddressLive()}, extracted so the rule is unit-testable
     * without the Hilt graph this Application needs.
     *
     * <p>The invariant is not merely "throws on null" but that the post-cutover
     * arm NEVER reaches {@code dashjFallback}: both fallbacks ({@link
     * #currentReceiveAddress()}, {@link #freshReceiveAddress()}) read the HELD
     * dashj chain, whose pointer is frozen wherever the restore left it.
     *
     * @throws ReceiveAddressUnavailableException when the engine owns the chain
     *     and had no answer.
     */
    @VisibleForTesting
    @NotNull
    static Address decideLiveReceiveAddress(
            @Nullable final Address live,
            @NotNull final java.util.function.BooleanSupplier cutoverOwned,
            @NotNull final String which,
            @NotNull final java.util.function.Supplier<Address> dashjFallback) {
        if (live != null) {
            return live;
        }
        if (cutoverOwned.getAsBoolean()) {
            throw new ReceiveAddressUnavailableException(
                    "no engine " + which + " receive address after cutover; refusing to serve the "
                            + "held dashj chain's frozen address");
        }
        return dashjFallback.get();
    }

    /**
     * {@link #freshReceiveAddress()} with a LIVE engine read. Post-cutover this
     * is the same engine address {@link #currentReceiveAddressLive()} returns
     * (see {@link #freshReceiveAddress()} for why the two coincide there);
     * pre-cutover it is dashj's per-invoice handout, unchanged.
     *
     * <p>BLOCKS: off-main callers only — pre-cutover it still forces dashj's
     * synchronous full-wallet save.
     */
    @NotNull
    @Override
    public Address freshReceiveAddressLive() {
        return decideLiveReceiveAddress(
                liveSdkReceiveAddressOrNull(), this::cutoverOwnershipCommitted, "fresh",
                this::freshReceiveAddress);
    }

    /**
     * A destination for the user's OWN money that was never advertised — the
     * engine's next unused INTERNAL (change) address post-cutover.
     *
     * <p>See {@code WalletData.unadvertisedDestinationLive}: a self-transfer
     * must not be paid to the address the Receive screen is showing, because
     * post-cutover that address is the same one
     * {@link #freshReceiveAddressLive()} returns, and a counterparty who was
     * handed the QR and never paid it can watch it.
     *
     * <p><b>Post-cutover this FAILS rather than falling back.</b> There is no
     * safe fallback on this side: {@link #freshReceiveAddress()} is itself
     * overlaid, so on a warm cache it returns the very advertised address this
     * method exists to avoid — a fallback there would silently reintroduce the
     * leak precisely when the engine read is failing. Every caller must catch
     * this strictly BEFORE broadcast and report not-sent — today's three
     * ({@code ShieldedTransferExecutor}, {@code CoinJoinFundsMigrationService},
     * {@code SweepWalletFragment}) all do — so failing is merely a retry;
     * leaking would be permanent and invisible.
     *
     * <p>Pre-cutover it returns the REAL dashj fresh key — read straight off the
     * wallet, deliberately not through the overlaid accessor — which is what
     * these paths used before the SDK overlay existed and is already distinct
     * from the advertised current key.
     *
     * <p>BLOCKS on the SDK FFI: off-main callers only.
     *
     * @throws IllegalStateException post-cutover when no unadvertised
     *     destination can be obtained.
     */
    @NotNull
    @Override
    public Address unadvertisedDestinationLive() {
        // Attempt the SDK read FIRST, then take the ownership snapshot. The read
        // gates on the live cutover flag under the service's own lock, so a
        // cutover that commits before it runs is honoured; taking the snapshot
        // first meant a cutover committing just after it would skip the SDK and
        // issue a dashj key that is NOT guaranteed to differ from the engine's
        // advertised address.
        final de.schildbach.wallet.service.platform.sdk.CutoverUiDataService service =
                cutoverUiDataService;
        final de.schildbach.wallet.service.platform.sdk.CutoverUiDataService.BoundEngineAddress bound =
                service != null ? service.sdkUnadvertisedAddressLiveBlockingWithBinding() : null;
        final boolean cutoverActive = cutoverOwnershipCommitted();
        // The binding is re-validated HERE — after the ownership answer the
        // decision below is made with, as late as this seam can manage. The read
        // validates its own generation on the way out, but that left a gap: a
        // Reset Wallet could wipe wallet A and activate wallet B in between, and
        // B's true ownership then ACCEPTED A's address — a self-transfer of B's
        // funds to an address only the erased wallet can spend. Carrying the
        // generation with the address closes that: a bumped generation is
        // refused, and the refusal post-cutover is a throw, never a dashj key.
        //
        // What remains is the window after this check, which no snapshot can
        // close — the funding wallet is chosen downstream, so a strict guarantee
        // would need the destination to be re-validated at spend time.
        final Address unadvertised =
                bound != null && service.receiveBindingStillCurrent(bound.getGeneration())
                        ? toDashjAddressOrNull(bound.getAddress())
                        : null;
        return decideUnadvertisedDestination(cutoverActive, unadvertised, () -> {
            // NOT freshReceiveAddress(): that accessor is overlaid and would
            // serve the cached engine RECEIVE address. Go straight to dashj.
            org.bitcoinj.core.Context.propagate(Constants.CONTEXT);
            return wallet.freshReceiveAddress();
        });
    }

    /**
     * The post-cutover-or-not decision behind {@link #unadvertisedDestinationLive()},
     * extracted so it is unit-testable without standing up the whole Hilt graph
     * this Application needs.
     *
     * <p>The invariant worth pinning is not merely "throws on null" but that the
     * post-cutover arm NEVER reaches {@code dashjFreshKey} — a fallback there is
     * exactly the defect that shipped once already, because the obvious
     * candidate ({@code freshReceiveAddress()}) is itself overlaid and hands back
     * the advertised address on a warm cache.
     *
     * @throws IllegalStateException post-cutover when [unadvertised] is null.
     */
    @VisibleForTesting
    @NotNull
    static Address decideUnadvertisedDestination(
            final boolean cutoverActive,
            @Nullable final Address unadvertised,
            @NotNull final java.util.function.Supplier<Address> dashjFreshKey) {
        if (cutoverActive) {
            if (unadvertised == null) {
                throw new IllegalStateException(
                        "no unadvertised destination available post-cutover; refusing to pay a "
                                + "self-transfer to the advertised receive address");
            }
            return unadvertised;
        }
        return dashjFreshKey.get();
    }

    @NotNull
    @Override
    public String getNetworkId() {
        return getNetworkParameters().getId();
    }

    @NotNull
    @Override
    public String currentReceiveAddressString() {
        return currentReceiveAddress().toBase58();
    }

    @NotNull
    @Override
    public String freshReceiveAddressString() {
        return freshReceiveAddress().toBase58();
    }

    @NotNull
    public Coin getWalletBalance() {
        awaitDeferredWalletLoad();
        // Phase 5d: post-cutover the dashj wallet is held/frozen, so the SDK
        // balance (non-null only after a committed cutover) wins.
        final Coin sdkBalance = cutoverUiDataService != null ? cutoverUiDataService.sdkBalanceOrNull() : null;
        if (sdkBalance != null) {
            return sdkBalance;
        }
        if (wallet == null || walletBalanceObserver == null) {
            return Coin.ZERO;
        }
        if (!walletBalanceObserver.isSeeded()) {
            // Cold start: the observer's async DataStore seed hasn't landed yet and its
            // StateFlow still holds the Coin.ZERO construction value — a widget render
            // through this redirect would show zero. Read the wallet directly instead
            // (pre-cutover only; post-cutover the SDK overlay above already served).
            org.bitcoinj.core.Context.propagate(Constants.CONTEXT);
            return wallet.getBalance(Wallet.BalanceType.ESTIMATED);
        }

        // Accepted residual staleness: the observer refreshes through a ~500ms-throttled
        // wallet-change listener, so this cached value can trail a just-landed tx by up
        // to the throttle window; the event-driven widget pushes re-render right after,
        // so it self-corrects.
        return  walletBalanceObserver.getTotalBalance().getValue();
    }

    @Override
    public int spendableUtxoCount() {
        awaitDeferredWalletLoad();
        // Post-cutover the dashj wallet is HELD, so its UTXO set is frozen at
        // the cutover snapshot (or empty on a fresh restore) — and unlike the
        // balance this count was never overlaid. Its consumer is the shielded
        // max-fee reserve, which sizes itself at ~148 bytes per input, so a
        // stale count under-reserves (the max-shield retry fails again) or
        // over-reserves (the user cannot shield their full balance). Serve the
        // SDK's live count instead. Null = keep dashj: pre-cutover always, and
        // post-cutover until the SDK scan has caught up — see
        // CutoverUiDataService.sdkSpendableUtxoCountOrNull for why this one
        // deliberately does NOT hold a last-known value the way the balance does.
        final Integer sdkCount = cutoverUiDataService != null
                ? cutoverUiDataService.sdkSpendableUtxoCountOrNull()
                : null;
        if (sdkCount != null) {
            return sdkCount;
        }

        final Wallet wallet = this.wallet;
        if (wallet == null) {
            return 0;
        }
        // the exact output set getBalance(ESTIMATED) sums — see the interface doc
        return wallet.calculateAllSpendCandidates(false, false).size();
    }

    @NonNull
    @Override
    public Flow<Coin> observeTotalBalance() {
        awaitDeferredWalletLoad();
        if (wallet == null || walletBalanceObserver == null) {
            return FlowKt.emptyFlow();
        }

        // Phase 5d: cutover-aware. Pre-cutover the overlay's SDK side is
        // permanently null, so this is the dashj feed unchanged; after a
        // committed cutover the SDK's live L1 balance wins (the dashj
        // wallet is held and its balance freezes).
        if (cutoverUiDataService != null) {
            return cutoverUiDataService.overlayTotalBalance(walletBalanceObserver.getTotalBalance());
        }
        return walletBalanceObserver.getTotalBalance();
    }

    @NonNull
    @Override
    public Flow<Coin> observeBalance(
        @NonNull Wallet.BalanceType balanceType,
        @Nullable CoinSelector coinSelector
    ) {
        awaitDeferredWalletLoad();
        if (wallet == null || walletBalanceObserver == null) {
            return FlowKt.emptyFlow();
        }

        // Phase 5d/B7: cutover-aware for the selector-less ESTIMATED and
        // ESTIMATED_SPENDABLE streams (what the neutral facade's
        // observeEstimatedBalance() serves, and what the Create-Username funding
        // gate reads via observeBalance(ESTIMATED_SPENDABLE)): post-cutover dashj's
        // held wallet has no coins, so both freeze at 0, and the SDK's live total
        // (which sums the same unspent-output set — the correct spendable figure
        // post-cutover) wins via the same overlay observeTotalBalance() uses —
        // pre-cutover the SDK side is permanently null and dashj values pass through
        // unchanged. Selector-based streams stay dashj-fed: they serve send-path
        // coin selection, which another track owns.
        if (cutoverUiDataService != null
                && (balanceType == Wallet.BalanceType.ESTIMATED
                        || balanceType == Wallet.BalanceType.ESTIMATED_SPENDABLE)
                && coinSelector == null) {
            return cutoverUiDataService.overlayTotalBalance(
                    walletBalanceObserver.observe(balanceType, null), balanceType.name());
        }

        return walletBalanceObserver.observe(balanceType, coinSelector);
    }

    @NonNull
    @Override
    public Flow<Coin> observeMaxOutputBalance() {
        awaitDeferredWalletLoad();
        if (wallet == null || walletBalanceObserver == null) {
            return FlowKt.emptyFlow();
        }

        // Phase 5d: the send screen's "max sendable" DISPLAY feed. The dashj
        // max-output-coin-selector balance (ESTIMATED total minus the fee to spend
        // it all) is a selector-based stream, so the plain observeBalance() overlay
        // deliberately skips it. Post-cutover the held dashj wallet has no coins, so
        // this freezes at 0; the SDK's ACCOUNT-AWARE max-sendable figure (BIP44
        // spendable + DashPay receival confirmed net of per-sweep fee headroom —
        // what the send-all's sweep-then-drain actually delivers) wins via
        // overlayMaxSendableBalance, which itself falls back to the SDK's live
        // total when the account-level snapshot is unavailable — pre-cutover both
        // SDK sides are permanently null and the dashj max-output value passes
        // through unchanged. This feeds only the DISPLAYED available balance /
        // max-amount cap (and the send-all detection keyed off it); the real
        // send's coin selection is owned independently by SendCoinsTaskRunner
        // and is untouched.
        final Flow<Coin> maxOutput =
                walletBalanceObserver.observe(Wallet.BalanceType.ESTIMATED, new MaxOutputAmountCoinSelector());
        if (cutoverUiDataService != null) {
            return cutoverUiDataService.overlayMaxSendableBalance(maxOutput);
        }
        return maxOutput;
    }


    @NonNull
    @Override
    public Flow<Transaction> observeTransactions(
        boolean withConfidence,
        @NonNull WalletTransactionFilter... filters
    ) {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            return FlowKt.emptyFlow();
        }

        return new WalletObserver(wallet).observeTransactions(withConfidence, filters);
    }

    @NonNull
    @Override
    public Flow<Unit> observeWalletChanged() {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            return FlowKt.emptyFlow();
        }

        return new WalletObserver(wallet).observeWalletChanged();
    }

    @NonNull
    @Override
    public Flow<Unit> observeWalletReset() {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            return FlowKt.emptyFlow();
        }

        return new WalletObserver(wallet).observeWalletReset();
    }

    @NonNull
    @Override
    public Flow<List<AuthenticationKeyUsage>> observeAuthenticationKeyUsage() {
        awaitDeferredWalletLoad();
        if (wallet == null || authenticationGroupExtension == null) {
            return FlowKt.emptyFlow();
        }
        return new MasternodeObserver(authenticationGroupExtension).observeAuthenticationKeyUsage();
    }

    @Nullable
    @Override
    public Transaction getTransaction(@NonNull Sha256Hash hash) {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            return null;
        }

        return wallet.getTransaction(hash);
    }

    @NonNull
    @Override
    public Collection<Transaction> getTransactions(@NonNull WalletTransactionFilter... filters) {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            return Lists.newArrayList();
        }
        Set<Transaction> transactions = wallet.getTransactions(true);

        if (filters.length == 0) {
            return transactions;
        }

        ArrayList<Transaction> filteredTransactions = new ArrayList<>();

        for (Transaction tx : transactions) {
            for (WalletTransactionFilter filter : filters) {
                if (filter.matches(tx)) {
                    filteredTransactions.add(tx);
                    break;
                }
            }
        }

        return filteredTransactions;
    }

    @Override
    @NonNull
    public String transactionSetFingerprint() {
        awaitDeferredWalletLoad();
        return TransactionSetFingerprint.of(wallet);
    }

    @Override
    public long walletChangeCount() {
        awaitDeferredWalletLoad();
        return walletChangeCounter.count(wallet);
    }

    @NonNull
    @Override
    public Collection<TransactionWrapper> wrapAllTransactions(@NonNull TransactionWrapperFactory... wrapperFactories) {
        awaitDeferredWalletLoad();
        org.bitcoinj.core.Context.propagate(Constants.CONTEXT);
        return TransactionWrapperHelper.INSTANCE.wrapTransactions(
                wallet.getTransactions(true),
                wallet,
                Constants.NETWORK_PARAMETERS,
                wrapperFactories,
                true
        );
    }

    @NonNull
    @Override
    public Collection<TransactionWrapper> wrapMatchingTransactions(@NonNull TransactionWrapperFactory... wrapperFactories) {
        awaitDeferredWalletLoad();
        // Read once: a wipe or replacement can change the field, and the transactions must be
        // classified against the wallet they came from
        Wallet wallet = this.wallet;
        if (wallet == null) {
            return Collections.emptyList();
        }
        org.bitcoinj.core.Context.propagate(Constants.CONTEXT);
        return TransactionWrapperHelper.INSTANCE.wrapTransactions(
                wallet.getTransactions(true),
                wallet,
                Constants.NETWORK_PARAMETERS,
                wrapperFactories,
                false
        );
    }

    @NonNull
    @Override
    public Flow<Transaction> observeMostRecentTransaction() {
        awaitDeferredWalletLoad();
        if (wallet == null) {
            return FlowKt.emptyFlow();
        }
        return new WalletMostRecentTransactionsObserver(wallet).observe();
    }

    // wallets from v5.17.5 and earlier do not have a BIP44 path
    public boolean isWalletUpgradedToBIP44() {
        awaitDeferredWalletLoad();
        return wallet != null && wallet.hasKeyChain(Constants.BIP44_PATH);
    }

    @NonNull
    @Override
    public NetworkParameters getNetworkParameters() {
        return Constants.NETWORK_PARAMETERS;
    }

    @Override
    public void attachOnWalletWipedListener(@NonNull Function1<? super Continuation<? super Unit>,?> listener) {
        wipeListeners.add(listener);
    }

    @Override
    public void detachOnWalletWipedListener(@NonNull Function1<? super Continuation<? super Unit>,?> listener) {
        wipeListeners.remove(listener);
    }

    @Override
    public boolean canAffordIdentityCreation() {
        return !getWalletBalance().isLessThan(Constants.DASH_PAY_FEE);
    }

    @Override
    public boolean lockOutput(@NotNull TransactionOutPoint outPoint) {
        awaitDeferredWalletLoad();
        if (wallet != null) {
            wallet.lockOutput(outPoint);
            return true;
        }

        return false;
    }
}
