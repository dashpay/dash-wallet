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

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.os.AsyncTask;
import android.os.Bundle;
import androidx.preference.PreferenceManager;
import android.text.Spannable;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.widget.RemoteViews;

import org.bitcoinj.core.Coin;
import org.bitcoinj.utils.Fiat;
import org.dash.wallet.common.money.MonetaryFormat;
import org.dash.wallet.common.Configuration;
import org.dash.wallet.common.data.WalletUIConfig;
import org.dash.wallet.common.data.entity.ExchangeRate;
import org.dash.wallet.common.util.GenericUtils;
import org.dash.wallet.common.util.MonetarySpannable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;

import dagger.hilt.EntryPoint;
import dagger.hilt.InstallIn;
import dagger.hilt.android.EntryPointAccessors;
import dagger.hilt.components.SingletonComponent;
import de.schildbach.wallet.database.dao.ExchangeRatesDao;
import de.schildbach.wallet.ui.OnboardingActivity;
import de.schildbach.wallet.ui.payments.QuickReceiveActivity;
import de.schildbach.wallet.ui.send.SendCoinsQrActivity;
import de.schildbach.wallet_test.R;

import static org.dash.wallet.common.util.Constants.PREFIX_ALMOST_EQUAL_TO;

/**
 * @author Andreas Schildbach
 */
public class WalletBalanceWidgetProvider extends AppWidgetProvider {
    @EntryPoint
    @InstallIn(SingletonComponent.class)
    interface BalanceWidgetEntryPoint {
        ExchangeRatesDao provideExchangeRatesDao();
        WalletUIConfig provideWalletUIConfig();
    }

    private static final Logger log = LoggerFactory.getLogger(WalletBalanceWidgetProvider.class);

    private static final class WidgetData {
        private final ExchangeRate exchangeRate;
        private final boolean hideBalance;

        private WidgetData(final ExchangeRate exchangeRate, final boolean hideBalance) {
            this.exchangeRate = exchangeRate;
            this.hideBalance = hideBalance;
        }
    }

    /** Values and visibility used to render the two widget balance rows. */
    static final class BalanceDisplay {
        private final CharSequence dashBalance;
        private final CharSequence localBalance;
        private final boolean localBalanceVisible;

        private BalanceDisplay(final CharSequence dashBalance, final CharSequence localBalance,
                               final boolean localBalanceVisible) {
            this.dashBalance = dashBalance;
            this.localBalance = localBalance;
            this.localBalanceVisible = localBalanceVisible;
        }

        /** Returns the value rendered in the Dash balance row. */
        CharSequence getDashBalance() {
            return dashBalance;
        }

        /** Returns the value rendered in the local-currency row. */
        CharSequence getLocalBalance() {
            return localBalance;
        }

        /** Returns whether the local-currency row should be visible. */
        boolean isLocalBalanceVisible() {
            return localBalanceVisible;
        }
    }

    /** Selects masked or formatted values and local-row visibility for the widget. */
    static BalanceDisplay createBalanceDisplay(final CharSequence balance, final CharSequence localBalance,
                                               final boolean hideBalance, final CharSequence hiddenBalance) {
        if (hideBalance) {
            return new BalanceDisplay(hiddenBalance, hiddenBalance, true);
        }

        return new BalanceDisplay(balance, localBalance, localBalance != null);
    }

    private Coin getBalance(Context context) {
        final WalletApplication application = (WalletApplication) context.getApplicationContext();
        // Through the seam (not wallet.getBalance directly): cutover-aware.
        return application.getWalletBalance();
    }

    @Override
    public void onUpdate(final Context context, final AppWidgetManager appWidgetManager, final int[] appWidgetIds) {
        if (!walletNotReady(context)) {
            updateWidgets(context, appWidgetManager, appWidgetIds, getBalance(context));
        } else {
            afterLaunchWalletLoad(context, () -> {
                // Asked again: widgets added or removed while the wallet loaded.
                final int[] ids = appWidgetManager.getAppWidgetIds(
                        new ComponentName(context, WalletBalanceWidgetProvider.class));
                updateWidgets(context, appWidgetManager, ids, getBalance(context));
            });
        }
    }

    @Override
    public void onAppWidgetOptionsChanged(final Context context, final AppWidgetManager appWidgetManager,
                                          final int appWidgetId, final Bundle newOptions) {
        if (!walletNotReady(context)) {
            updateWidget(context, appWidgetManager, appWidgetId, newOptions, getBalance(context));
        } else {
            afterLaunchWalletLoad(context, () -> updateWidget(context, appWidgetManager, appWidgetId,
                    getAppWidgetOptions(appWidgetManager, appWidgetId), getBalance(context)));
        }
    }

    /**
     * An update that arrived while the launch's wallet load runs: the widget's
     * own update can be what started the process, and nothing else may
     * refresh the widget then (the blockchain service is not started for a
     * widget). Keeps the broadcast open (goAsync, which also keeps the
     * process from being reclaimed) until the load has finished, then renders
     * through the normal path, reading the balance at that moment, so no older
     * snapshot can land after a newer update. A load that fails leaves the
     * widget as it is. When no launch load is running (a safe-mode retry),
     * the widget is left as it is; the retry refreshes it.
     */
    private void afterLaunchWalletLoad(final Context context, final Runnable render) {
        final WalletApplication application = (WalletApplication) context.getApplicationContext();
        if (!application.isLaunchWalletLoadInProgress()) {
            return;
        }
        final PendingResult pending = goAsync();
        final boolean waiting = application.whenLaunchWalletLoadFinishes(loaded -> {
            try {
                if (loaded && !walletNotReady(context)) {
                    render.run();
                }
            } catch (final RuntimeException x) { // system server dead?
                log.warn("cannot update app widgets after the wallet load", x);
            } finally {
                pending.finish();
            }
        });
        if (!waiting) {
            pending.finish();
        }
    }

    public static void updateWidgets(final Context context, final Coin balance) {
        final AppWidgetManager appWidgetManager = AppWidgetManager.getInstance(context);
        final ComponentName providerName = new ComponentName(context, WalletBalanceWidgetProvider.class);
        try {
            final int[] appWidgetIds = appWidgetManager.getAppWidgetIds(providerName);
            if (appWidgetIds.length > 0) {
                updateWidgets(context, appWidgetManager, appWidgetIds, balance);
            }
        } catch (final RuntimeException x) {// system server dead?
            log.warn("cannot update app widgets", x);
        }
    }

    private static void updateWidgets(final Context context, final AppWidgetManager appWidgetManager,
                                      final int[] appWidgetIds, final Coin balance) {
        for (final int appWidgetId : appWidgetIds) {
            final Bundle options = getAppWidgetOptions(appWidgetManager, appWidgetId);
            updateWidget(context, appWidgetManager, appWidgetId, options, balance);
        }
    }

    @SuppressLint("WrongConstant")
    private static void updateWidget(final Context context, final AppWidgetManager appWidgetManager,
                                     final int appWidgetId, final Bundle appWidgetOptions, final Coin balance) {

        final RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.wallet_balance_widget_content);
        boolean walletNotReady = walletNotReady(context);
        views.setViewVisibility(R.id.main_pane, walletNotReady ? View.GONE : View.VISIBLE);
        views.setViewVisibility(R.id.wallet_not_initialized_message, walletNotReady ? View.VISIBLE : View.GONE);
        views.setOnClickPendingIntent(R.id.widget_button_balance,
                PendingIntent.getActivity(context, 0, OnboardingActivity.createIntent(context), PendingIntent.FLAG_IMMUTABLE));

        if (walletNotReady) {
            appWidgetManager.updateAppWidget(appWidgetId, views);
            return;
        }

        final Configuration config = new Configuration(PreferenceManager.getDefaultSharedPreferences(context));
        final MonetaryFormat btcFormat = config.getFormat();

        final Spannable balanceStr = new MonetarySpannable(
                btcFormat.noCode(),
                org.dash.wallet.common.money.Coin.valueOf(balance.getValue())
        ).applyMarkup(null, MonetarySpannable.STANDARD_INSIGNIFICANT_SPANS);

        new AsyncTask<Context, Void, WidgetData>() {
            private final ExchangeRatesDao exchangeRatesDao =
                EntryPointAccessors.fromApplication(context, BalanceWidgetEntryPoint.class).provideExchangeRatesDao();
            private final WalletUIConfig walletUIConfig =
                    EntryPointAccessors.fromApplication(context, BalanceWidgetEntryPoint.class).provideWalletUIConfig();


            @Override
            protected WidgetData doInBackground(Context... contexts) {
                final ExchangeRate exchangeRate = exchangeRatesDao.getRateSync(walletUIConfig.getExchangeCurrencyCodeBlocking());
                return new WidgetData(exchangeRate, walletUIConfig.getAutoHideBalanceBlocking());
            }

            @Override
            protected void onPostExecute(WidgetData widgetData) {
                super.onPostExecute(widgetData);

                final ExchangeRate exchangeRate = widgetData.exchangeRate;
                final Spannable localBalanceStr;
                if (exchangeRate != null && exchangeRate.getFiat().isPositive()) {
                    org.dash.wallet.common.money.ExchangeRate rate = new org.dash.wallet.common.money.ExchangeRate(
                            org.dash.wallet.common.money.Coin.COIN, exchangeRate.getFiat());
                    final org.dash.wallet.common.money.Fiat localBalance =
                            rate.coinToFiat(org.dash.wallet.common.money.Coin.valueOf(balance.getValue()));
                    final MonetaryFormat localFormat = Constants.LOCAL_FORMAT.code(0,
                            PREFIX_ALMOST_EQUAL_TO + GenericUtils.INSTANCE.currencySymbol(exchangeRate.getCurrencyCode()));
                    final Object[] prefixSpans = new Object[]{MonetarySpannable.SMALLER_SPAN,
                            new ForegroundColorSpan(context.getResources().getColor(R.color.fg_less_significant))};
                    localBalanceStr = new MonetarySpannable(localFormat, localBalance).applyMarkup(prefixSpans,
                            MonetarySpannable.STANDARD_INSIGNIFICANT_SPANS);
                } else {
                    localBalanceStr = null;
                }

                final BalanceDisplay display = createBalanceDisplay(
                        balanceStr,
                        localBalanceStr,
                        widgetData.hideBalance,
                        context.getString(R.string.appwidget_balance_hidden));
                views.setTextViewText(R.id.widget_wallet_balance_btc, display.getDashBalance());
                views.setViewVisibility(R.id.widget_wallet_balance_local,
                        display.isLocalBalanceVisible() ? View.VISIBLE : View.GONE);
                views.setTextViewText(R.id.widget_wallet_balance_local, display.getLocalBalance());

                if (appWidgetOptions != null) {
                    final int minWidth = appWidgetOptions.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH);
                    views.setViewVisibility(R.id.widget_button_request, minWidth > 200 ? View.VISIBLE : View.GONE);
                    views.setViewVisibility(R.id.widget_button_send_qr, minWidth > 100 ? View.VISIBLE : View.GONE);
                }

                views.setOnClickPendingIntent(R.id.widget_button_balance,
                        PendingIntent.getActivity(context, 0, OnboardingActivity.createIntent(context), PendingIntent.FLAG_IMMUTABLE));
                views.setOnClickPendingIntent(R.id.widget_button_request,
                        PendingIntent.getActivity(context, 0, QuickReceiveActivity.createIntent(context), PendingIntent.FLAG_IMMUTABLE));
                views.setOnClickPendingIntent(R.id.widget_button_send_qr,
                        PendingIntent.getActivity(context, 0, SendCoinsQrActivity.createIntent(context, true), PendingIntent.FLAG_IMMUTABLE));

                appWidgetManager.updateAppWidget(appWidgetId, views);
            }
        }.execute(context);
    }

    private static Bundle getAppWidgetOptions(final AppWidgetManager appWidgetManager, final int appWidgetId) {
        try {
            final Method getAppWidgetOptions = AppWidgetManager.class.getMethod("getAppWidgetOptions", Integer.TYPE);
            final Bundle options = (Bundle) getAppWidgetOptions.invoke(appWidgetManager, appWidgetId);
            return options;
        } catch (final Exception x) {
            return null;
        }
    }

    /**
     * No wallet to show. Every widget callback runs on the main thread, and
     * while a wallet load runs getWallet() would wait there for its parse
     * (seconds on a large wallet at every launch, minutes for a safe-mode
     * retry): a broadcast ANR, or an input-dispatch ANR on the screen waiting
     * for the load. So a load in progress counts as not ready, and the widget
     * is left as it is, then rendered once the launch's load has finished
     * (afterLaunchWalletLoad), or by a successful safe-mode retry
     * (WalletApplication.completeSafeModeRetry).
     */
    private static boolean walletNotReady(Context context) {
        final WalletApplication application = (WalletApplication) context.getApplicationContext();
        return application.isSafeModeRetryInProgress() || application.isLaunchWalletLoadInProgress()
                || application.getWallet() == null;
    }
}
