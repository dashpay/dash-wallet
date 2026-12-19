/*
 * Copyright 2014-2015 the original author or authors.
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

package org.dash.wallet.common;

import static java.lang.Math.max;

import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.content.SharedPreferences.Editor;
import android.content.SharedPreferences.OnSharedPreferenceChangeListener;
import android.net.Uri;
import android.text.format.DateUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.common.base.Strings;

import org.dash.wallet.common.money.Coin;
import org.dash.wallet.common.money.MonetaryFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * @author Andreas Schildbach
 */
public class Configuration {
    public final int lastVersionCode;

    private final SharedPreferences prefs;

    public static final String PREFS_KEY_CONNECTIVITY_NOTIFICATION = "connectivity_notification";
    public static final String PREFS_KEY_TRUSTED_PEER = "trusted_peer";
    public static final String PREFS_KEY_TRUSTED_PEER_ONLY = "trusted_peer_only";
    public static final String PREFS_KEY_REMIND_BALANCE = "remind_balance";
    public static final String PREFS_KEY_REMIND_BALANCE_TIME = "remind_balance_time";
    private static final String PREFS_KEY_PREVIOUS_VERSION = "previous_version";
    private static final String PREFS_KEY_STORED_BALANCE_UNTRUSTED = "stored_balance_untrusted";
    public static final String PREFS_KEY_AUTO_LOGOUT_ENABLED = "auto_logout_enabled";
    public static final String PREFS_KEY_AUTO_LOGOUT_MINUTES = "auto_logout_minutes";
    private static final String PREFS_KEY_SPENDING_CONFIRMATION_ENABLED = "spending_confirmation_enabled";
    private static final String PREFS_KEY_BIOMETRIC_LIMIT = "biometric_limit";
    public static final String PREFS_KEY_ANALYTICS_ENABLED = "analytics_enabled";

    private static final String PREFS_KEY_LAST_VERSION = "last_version";
    private static final String PREFS_KEY_LAST_USED = "last_used";
    private static final String PREFS_KEY_BEST_CHAIN_HEIGHT_EVER = "best_chain_height_ever";
    private static final String PREFS_KEY_BEST_HEADER_HEIGHT_EVER = "best_header_height_ever";
    public static final String PREFS_KEY_REMIND_BACKUP = "remind_backup";
    private static final String PREFS_KEY_LAST_BACKUP = "last_backup";
    public static final String PREFS_KEY_REMIND_BACKUP_SEED = "remind_backup_seed";
    private static final String PREFS_KEY_LAST_BACKUP_SEED_TIME = "last_backup_seed_time";
    private static final String PREFS_KEY_LAST_ENCRYPT_KEYS = "last_encrypt_keys";
    private static final String PREFS_KEY_LAST_BLOCKCHAIN_RESET = "last_blockchain_reset";

    private static final String PREFS_REMIND_ENABLE_FINGERPRINT = "remind_enable_fingerprint";
    private static final String PREFS_ENABLE_FINGERPRINT = "enable_fingerprint";
    public static final String PREFS_RESTORING_BACKUP = "restoring_backup";
    public static final String PREFS_PIN_LENGTH = "pin_length";
    private static final String PREFS_IMGUR_DELETE_HASH = "imgur_delete_hash";
    private static final String PREFS_UPLOAD_POLICY = "upload_policy_accepted_";
    private static final String PREFS_INVITER = "inviter";
    private static final String PREFS_INVITER_CONTACT_REQUEST_SENT_INFO = "inviter_contact_request_sent_info";
    private static final String PREFS_ONBOARDING_STAGE = "onboarding_state";
    public static final String PREFS_KEY_LAST_UPHOLD_BALANCE = "last_uphold_balance";

    private static final int PREFS_DEFAULT_BTC_SHIFT = 0;
    public static final int PREFS_DEFAULT_BTC_PRECISION = 8;
    public static final String PREFS_KEY_IS_DASH_TO_FIAT_DIRECTION = "is_dash_to_fiat_direction";
    public static final String PREFS_KEY_SHOW_NOTIFICATIONS_EXPLAINER = "show_notifications_explainer";
    public static final String PREFS_KEY_SHOW_TAX_CATEGORY_EXPLAINER = "show_tax_catagory_explainer";
    public static final String PREFS_KEY_SHOW_TAX_CATEGORY_INSTALLTIME = "show_tax_catagory_install_time";
    public static final String PREFS_KEY_RESET_BLOCKCHAIN_PENDING = "reset_blockchain_pending";
    private static final long DISABLE_NOTIFICATIONS = -1;


    // UUID
    public static final String PREFS_UUID = "prefs_uuid";

    private static final Logger log = LoggerFactory.getLogger(Configuration.class);

    public Configuration(final SharedPreferences prefs) {
        this.prefs = prefs;
        this.lastVersionCode = prefs.getInt(PREFS_KEY_LAST_VERSION, 0);
    }

    @SuppressLint("ApplySharedPref")
    public void clear() {
        Editor edit = prefs.edit();
        try {
            edit.clear();
        } finally {
            edit.commit();
        }
    }

    /**
     * Like {@link #clear()}, but keeps the analytics opt-out (MO-1065): it is the user's
     * privacy choice, not wallet state. The wipe and the re-write go in one synchronous
     * commit, so a process death mid-reset can never leave the key missing (which would
     * read back as the "on" default).
     */
    @SuppressLint("ApplySharedPref")
    public void clearPreservingAnalytics() {
        final boolean analyticsEnabled = getAnalyticsEnabled();
        Editor edit = prefs.edit();
        try {
            edit.clear();
            edit.putBoolean(PREFS_KEY_ANALYTICS_ENABLED, analyticsEnabled);
        } finally {
            edit.commit();
        }
    }

    public int getBtcShift() {
        return PREFS_DEFAULT_BTC_SHIFT;
    }

    public Coin getBtcBase() {
        final int shift = getBtcShift();
        if (shift == 0)
            return Coin.COIN;
        else if (shift == 3)
            return Coin.MILLICOIN;
        else if (shift == 6)
            return Coin.MICROCOIN;
        else
            throw new IllegalStateException("cannot handle shift: " + shift);
    }

    @NonNull
    public MonetaryFormat getFormat() {
        final int minPrecision = 2;
        final int numberToRepeat = 1;
        final int decimalRepetitions = (PREFS_DEFAULT_BTC_PRECISION - minPrecision) / numberToRepeat;
        return new MonetaryFormat().shift(PREFS_DEFAULT_BTC_SHIFT).minDecimals(minPrecision).repeatOptionalDecimals(numberToRepeat,
                decimalRepetitions);
    }

    public boolean getConnectivityNotificationEnabled() {
        return prefs.getBoolean(PREFS_KEY_CONNECTIVITY_NOTIFICATION, false);
    }

    @Nullable
    public String getTrustedPeerHost() {
        return Strings.emptyToNull(prefs.getString(PREFS_KEY_TRUSTED_PEER, "").trim());
    }

    public boolean getTrustedPeerOnly() {
        return prefs.getBoolean(PREFS_KEY_TRUSTED_PEER_ONLY, false);
    }

    public boolean remindBalance() {
        return prefs.getBoolean(PREFS_KEY_REMIND_BALANCE, true);
    }

    public void setRemindBalance(final boolean remindBalance) {
        prefs.edit().putBoolean(PREFS_KEY_REMIND_BALANCE, remindBalance).apply();
    }

    public boolean getAutoLogoutEnabled() {
        return prefs.getBoolean(PREFS_KEY_AUTO_LOGOUT_ENABLED, true);
    }

    public void setAutoLogoutEnabled(final boolean enabled) {
        prefs.edit().putBoolean(PREFS_KEY_AUTO_LOGOUT_ENABLED, enabled).apply();
    }

    public int getAutoLogoutMinutes() {
        return prefs.getInt(PREFS_KEY_AUTO_LOGOUT_MINUTES, 1);
    }

    public void setAutoLogoutMinutes(final int minutes) {
        prefs.edit().putInt(PREFS_KEY_AUTO_LOGOUT_MINUTES, minutes).apply();
    }

    public boolean getSpendingConfirmationEnabled() {
        return prefs.getBoolean(PREFS_KEY_SPENDING_CONFIRMATION_ENABLED, true);
    }

    public void setSpendingConfirmationEnabled(final boolean enabled) {
        prefs.edit().putBoolean(PREFS_KEY_SPENDING_CONFIRMATION_ENABLED, enabled).apply();
    }

    public float getBiometricLimit() {
        return prefs.getFloat(PREFS_KEY_BIOMETRIC_LIMIT, 0.5f);
    }

    public void setBiometricLimit(final float limit) {
        prefs.edit().putFloat(PREFS_KEY_BIOMETRIC_LIMIT, limit).apply();
    }

    /** Whether the user allows Firebase analytics event collection (MO-1065). On by default. */
    public boolean getAnalyticsEnabled() {
        return prefs.getBoolean(PREFS_KEY_ANALYTICS_ENABLED, true);
    }

    /**
     * Persists the choice synchronously: an opt-out must be on disk before it is treated
     * as saved, or a process death could bring collection back on the next launch.
     *
     * @return whether the write reached disk
     */
    @SuppressLint("ApplySharedPref")
    public boolean setAnalyticsEnabled(final boolean enabled) {
        return prefs.edit().putBoolean(PREFS_KEY_ANALYTICS_ENABLED, enabled).commit();
    }

    public long getLastBackupTime() {
        return prefs.getLong(PREFS_KEY_LAST_BACKUP, 0);
    }

    public void armBackupReminder() {
        prefs.edit().putBoolean(PREFS_KEY_REMIND_BACKUP, true).apply();
    }

    public void disarmBackupReminder() {
        prefs.edit().putBoolean(PREFS_KEY_REMIND_BACKUP, false)
                .putLong(PREFS_KEY_LAST_BACKUP, System.currentTimeMillis()).apply();
    }

    public void armBackupSeedReminder() {
        prefs.edit()
                .putBoolean(PREFS_KEY_REMIND_BACKUP_SEED, true)
                .apply();
    }

    public void disarmBackupSeedReminder() {
        prefs.edit()
                .putBoolean(PREFS_KEY_REMIND_BACKUP_SEED, false)
                .apply();
    }

    public boolean getRemindBackupSeed() {
        return prefs.getBoolean(PREFS_KEY_REMIND_BACKUP_SEED, true);
    }

    public boolean lastBackupSeedReminderMoreThan24hAgo() {
        long lastReminder = prefs.getLong(PREFS_KEY_LAST_BACKUP_SEED_TIME, 0);
        if (lastReminder > 0) {
            long now = System.currentTimeMillis();
            return now - lastReminder > TimeUnit.HOURS.toMillis(24);
        }
        return false;
    }

    public long getLastBackupSeedTime() {
        return prefs.getLong(PREFS_KEY_LAST_BACKUP_SEED_TIME, 0);
    }

    public void setLastBackupSeedTime() {
        prefs.edit()
                .putLong(PREFS_KEY_LAST_BACKUP_SEED_TIME, System.currentTimeMillis())
                .apply();
    }

    public void resetBackupSeedReminderTimer() {
        prefs.edit().putLong(PREFS_KEY_LAST_BACKUP_SEED_TIME, -1).apply();
    }

    /**
     * @return whether the app was ever upgraded of if it's running on the first version in which
     * it was installed
     */
    public boolean wasUpgraded() {
        return prefs.getInt(PREFS_KEY_PREVIOUS_VERSION, 0) != 0;
    }

    public boolean versionCodeCrossed(final int currentVersionCode, final int triggeringVersionCode) {
        final boolean wasBelow = lastVersionCode < triggeringVersionCode;
        final boolean wasUsedBefore = lastVersionCode > 0;
        final boolean isNowAbove = currentVersionCode >= triggeringVersionCode;

        return wasUsedBefore && wasBelow && isNowAbove;
    }

    public void updateLastVersionCode(final int currentVersionCode) {
        Editor editor = prefs.edit();
        editor.putInt(PREFS_KEY_PREVIOUS_VERSION, prefs.getInt(PREFS_KEY_LAST_VERSION, 0));
        editor.putInt(PREFS_KEY_LAST_VERSION, currentVersionCode);
        editor.apply();

        if (currentVersionCode > lastVersionCode)
            log.info("detected app upgrade: " + lastVersionCode + " -> " + currentVersionCode);
        else if (currentVersionCode < lastVersionCode)
            log.warn("detected app downgrade: " + lastVersionCode + " -> " + currentVersionCode);
    }

    public long getLastUsedAgo() {
        final long now = System.currentTimeMillis();

        return now - prefs.getLong(PREFS_KEY_LAST_USED, 0);
    }

    public void touchLastUsed() {
        final long prefsLastUsed = prefs.getLong(PREFS_KEY_LAST_USED, 0);
        final long now = System.currentTimeMillis();
        prefs.edit().putLong(PREFS_KEY_LAST_USED, now).apply();

        log.info("just being used - last used {} minutes ago", (now - prefsLastUsed) / DateUtils.MINUTE_IN_MILLIS);
    }

    public int getBestChainHeightEver() {
        return prefs.getInt(PREFS_KEY_BEST_CHAIN_HEIGHT_EVER, 0);
    }

    public void maybeIncrementBestChainHeightEver(final int bestChainHeightEver) {
        if (bestChainHeightEver > getBestChainHeightEver())
            prefs.edit().putInt(PREFS_KEY_BEST_CHAIN_HEIGHT_EVER, bestChainHeightEver).apply();
    }

    public int getBestHeaderHeightEver() {
        return prefs.getInt(PREFS_KEY_BEST_HEADER_HEIGHT_EVER, 0);
    }

    public void maybeIncrementBestHeaderHeightEver(final int bestHeaderHeightEver) {
        if (bestHeaderHeightEver > getBestHeaderHeightEver())
            prefs.edit().putInt(PREFS_KEY_BEST_HEADER_HEIGHT_EVER, bestHeaderHeightEver).apply();
    }

    public int getBestHeightEver() {
        return max(getBestHeaderHeightEver(), getBestChainHeightEver());
    }

    public boolean isRestoringBackup() {
        return prefs.getBoolean(PREFS_RESTORING_BACKUP, false);
    }

    public void setRestoringBackup(final boolean isRestoringBackup) {
        prefs.edit().putBoolean(PREFS_RESTORING_BACKUP, isRestoringBackup).apply();
    }

    public void registerOnSharedPreferenceChangeListener(final OnSharedPreferenceChangeListener listener) {
        prefs.registerOnSharedPreferenceChangeListener(listener);
    }

    public void unregisterOnSharedPreferenceChangeListener(final OnSharedPreferenceChangeListener listener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener);
    }

    public boolean getRemindEnableFingerprint() {
        return prefs.getBoolean(PREFS_REMIND_ENABLE_FINGERPRINT, true);
    }

    public void setRemindEnableFingerprint(boolean remind) {
        prefs.edit().putBoolean(PREFS_REMIND_ENABLE_FINGERPRINT, remind).apply();
    }

    public boolean getEnableFingerprint() {
        return prefs.getBoolean(PREFS_ENABLE_FINGERPRINT, false);
    }

    public void setEnableFingerprint(boolean remind) {
        prefs.edit().putBoolean(PREFS_ENABLE_FINGERPRINT, remind).apply();
    }

    public int getPinLength() {
        return prefs.getInt(PREFS_PIN_LENGTH, 4);
    }

    public void setPinLength(int pinLength) {
        prefs.edit().putInt(PREFS_PIN_LENGTH, pinLength).apply();
    }

    public String getImgurDeleteHash() {
        return prefs.getString(PREFS_IMGUR_DELETE_HASH, "");
    }

    public void setImgurDeleteHash(String deleteHash) {
        prefs.edit().putString(PREFS_IMGUR_DELETE_HASH, deleteHash).apply();
    }

    public Boolean getAcceptedUploadPolicy(String service) {
        return prefs.getBoolean(PREFS_UPLOAD_POLICY + service, false);
    }

    public void setAcceptedUploadPolicy(String service, Boolean accepted) {
        prefs.edit().putBoolean(PREFS_UPLOAD_POLICY + service, accepted).apply();
    }

    public String getInviter() {
        return prefs.getString(PREFS_INVITER, null);
    }

    public void setInviter(String iviter) {
        prefs.edit().putString(PREFS_INVITER, iviter).apply();
    }

    public Boolean getInviterContactRequestSentInfoShown() {
        return prefs.getBoolean(PREFS_INVITER_CONTACT_REQUEST_SENT_INFO, false);
    }

    public void setInviterContactRequestSentInfoShown(Boolean shown) {
        prefs.edit().putBoolean(PREFS_INVITER_CONTACT_REQUEST_SENT_INFO, shown).apply();
    }

    public int getOnboardingStage() {
        return prefs.getInt(PREFS_ONBOARDING_STAGE, 0);
    }

    public void setOnboardingStage(final int onboardingStage) {
        prefs.edit().putInt(PREFS_ONBOARDING_STAGE, onboardingStage).apply();
    }

    public long getLastEncryptKeysTime() {
        return prefs.getLong(PREFS_KEY_LAST_ENCRYPT_KEYS, 0);
    }

    public void updateLastEncryptKeysTime() {
        prefs.edit().putLong(PREFS_KEY_LAST_ENCRYPT_KEYS, System.currentTimeMillis()).apply();
    }

    public long getLastBlockchainResetTime() {
        return prefs.getLong(PREFS_KEY_LAST_BLOCKCHAIN_RESET, 0);
    }

    public void updateLastBlockchainResetTime() {
        prefs.edit().putLong(PREFS_KEY_LAST_BLOCKCHAIN_RESET, System.currentTimeMillis()).apply();
    }

    public void setLastUpholdBalance(String balance) {
        prefs.edit().putString(PREFS_KEY_LAST_UPHOLD_BALANCE, balance).apply();
    }

    public String getLastUpholdBalance() {
        return prefs.getString(PREFS_KEY_LAST_UPHOLD_BALANCE, null);
    }

    public Boolean isDashToFiatDirection() {
        return prefs.getBoolean(PREFS_KEY_IS_DASH_TO_FIAT_DIRECTION, true);
    }

    public void setDashToFiatDirection(final Boolean isDashToFiatDirection) {
        prefs.edit().putBoolean(PREFS_KEY_IS_DASH_TO_FIAT_DIRECTION, isDashToFiatDirection).apply();
    }

    public boolean getShowNotificationsExplainer() {
        return prefs.getBoolean(PREFS_KEY_SHOW_NOTIFICATIONS_EXPLAINER, true);
    }

    public void setShowNotificationsExplainer(boolean needToShow) {
        prefs.edit().putBoolean(PREFS_KEY_SHOW_NOTIFICATIONS_EXPLAINER, needToShow).apply();
    }

    private long getRemindBalanceTime() {
        return prefs.getLong(PREFS_KEY_REMIND_BALANCE_TIME, 0);
    }

    private void setRemindBalanceTime(final long remindBalanceTime) {
        prefs.edit().putLong(PREFS_KEY_REMIND_BALANCE_TIME, remindBalanceTime).apply();
    }

    /**
     * The stored last-known balance could not be removed when another wallet was installed, so
     * it may be the previous wallet's. Kept here, apart from the store that failed. Synchronous.
     *
     * @return whether it was written
     */
    @SuppressLint("ApplySharedPref")
    public boolean markStoredBalanceUntrusted() {
        return prefs.edit().putBoolean(PREFS_KEY_STORED_BALANCE_UNTRUSTED, true).commit();
    }

    /** The stored last-known balance is the installed wallet's again (removed or rewritten). */
    public void clearStoredBalanceUntrusted() {
        if (prefs.contains(PREFS_KEY_STORED_BALANCE_UNTRUSTED)) {
            prefs.edit().remove(PREFS_KEY_STORED_BALANCE_UNTRUSTED).apply();
        }
    }

    public boolean isStoredBalanceUntrusted() {
        return prefs.getBoolean(PREFS_KEY_STORED_BALANCE_UNTRUSTED, false);
    }

    public boolean isTimeToRemindBalance() {
        final long now = System.currentTimeMillis();
        return remindBalance() && now >= getRemindBalanceTime();
    }

    public void setRemindBalanceTimeIn(final long durationMs) {
        final long now = System.currentTimeMillis();
        setRemindBalanceTime(now + durationMs);
    }

    // Tax Categories

    public boolean getHasDisplayedTaxCategoryExplainer() {
        return prefs.getBoolean(PREFS_KEY_SHOW_TAX_CATEGORY_EXPLAINER, false);
    }

    public void setHasDisplayedTaxCategoryExplainer() {
        prefs.edit().putBoolean(PREFS_KEY_SHOW_TAX_CATEGORY_EXPLAINER, true).apply();
    }

    public long getTaxCategoryInstallTime() {
        return prefs.getLong(PREFS_KEY_SHOW_TAX_CATEGORY_INSTALLTIME, 0L);
    }

    public void setTaxCategoryInstallTime(long time) {
        prefs.edit().putLong(PREFS_KEY_SHOW_TAX_CATEGORY_INSTALLTIME, time).apply();
    }

    // reset blockchain pending
    public boolean isResetBlockchainPending() {
        return prefs.getBoolean(PREFS_KEY_RESET_BLOCKCHAIN_PENDING, false);
    }
    public void setResetBlockchainPending() {
        prefs.edit().putBoolean(PREFS_KEY_RESET_BLOCKCHAIN_PENDING, true).apply();
    }
    public void clearResetBlockchainPending() {
        prefs.edit().putBoolean(PREFS_KEY_RESET_BLOCKCHAIN_PENDING, false).apply();
    }

    // CrowdNode was removed; these keys may remain from older versions
    private static final String[] OBSOLETE_CROWDNODE_KEYS = {
            "crowdnode_account_address", "crowdnode_primary_address", "crowdnode_staking_apy_last"
    };

    public boolean removeObsoleteCrowdNodePrefs() {
        boolean found = false;
        final SharedPreferences.Editor editor = prefs.edit();
        for (String key : OBSOLETE_CROWDNODE_KEYS) {
            if (prefs.contains(key)) {
                editor.remove(key);
                found = true;
            }
        }
        if (found) {
            editor.apply();
        }
        return found;
    }

    public String getUniqueId() {
        if (prefs.contains(PREFS_UUID)) {
            return prefs.getString(PREFS_UUID, UUID.randomUUID().toString());
        } else {
            String uuid = UUID.randomUUID().toString();
            prefs.edit().putString(PREFS_UUID, uuid).apply();
            return uuid;
        }
    }
}
