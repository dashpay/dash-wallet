/*
 * Copyright 2022 Dash Core Group.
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

package org.dash.wallet.integrations.uphold.api;

import android.content.Context;
import android.content.SharedPreferences;

import com.securepreferences.SecurePreferences;

import org.dash.wallet.integrations.uphold.data.UpholdApiException;
import org.dash.wallet.integrations.uphold.data.UpholdCard;
import org.dash.wallet.integrations.uphold.data.UpholdConstants;
import org.dash.wallet.integrations.uphold.data.UpholdTransaction;
import org.dash.wallet.integrations.uphold.utils.UpholdConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import javax.inject.Inject;

import kotlin.Deprecated;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.logging.HttpLoggingInterceptor;
import retrofit2.Call;
import retrofit2.Response;

public class UpholdClient {

    private static UpholdClient instance;
    final UpholdService service;
    private final Supplier<SharedPreferences> prefsFactory;
    // The same file read without decryption: enough to see which keys are
    // set, and no key derivation.
    private final Supplier<SharedPreferences> rawPrefsFactory;
    private final Supplier<String> accessTokenPrefKey;
    private final Object prefsLock = new Object();
    // Guarded by prefsLock; built on first use by getPrefs().
    private SharedPreferences prefs;
    private final String encryptionKey;
    // Loaded from prefs together with them; read through getAccessToken().
    private volatile String accessToken;
    private String otpToken;
    UpholdCard dashCard;
    final Map<String, List<String>> requirements = new HashMap<>();

    static final Logger log = LoggerFactory.getLogger(UpholdClient.class);

    private static final String UPHOLD_PREFS = "uphold_prefs.xml";
    public static final String UPHOLD_ACCESS_TOKEN = "access_token";

    private static final String OTP_REQUIRED_KEY = "OTP-Token";
    private static final String OTP_REQUIRED_VALUE = "required";

    protected UpholdConfig config;
    private Interceptor headerInterceptor = new Interceptor() {

        @Override
        public okhttp3.Response intercept(Interceptor.Chain chain) throws IOException {
            String accessToken = getAccessToken();
            if (accessToken != null) {
                Request.Builder requestBuilder = chain.request().newBuilder();
                requestBuilder.addHeader("Authorization", "Bearer " + accessToken);
                if (otpToken != null) {
                    requestBuilder.addHeader("OTP-Token", otpToken);
                }
                return chain.proceed(requestBuilder.build());
            }
            return chain.proceed(chain.request());
        }
    };

    private UpholdClient(Context context, String prefsEncryptionKey, UpholdConfig config) {
        this(
                prefsEncryptionKey,
                config,
                () -> new SecurePreferences(context, prefsEncryptionKey, UPHOLD_PREFS),
                () -> context.getSharedPreferences(UPHOLD_PREFS, Context.MODE_PRIVATE),
                // SecurePreferences stores each value under this hash of its key.
                () -> SecurePreferences.hashPrefKey(UPHOLD_ACCESS_TOKEN)
        );
    }

    UpholdClient(
            String prefsEncryptionKey,
            UpholdConfig config,
            Supplier<SharedPreferences> prefsFactory,
            Supplier<SharedPreferences> rawPrefsFactory,
            Supplier<String> accessTokenPrefKey
    ) {
        this.prefsFactory = prefsFactory;
        this.rawPrefsFactory = rawPrefsFactory;
        this.accessTokenPrefKey = accessTokenPrefKey;
        this.encryptionKey = prefsEncryptionKey;

        String baseUrl = UpholdConstants.CLIENT_BASE_URL;
        HttpLoggingInterceptor loggingIntercepter = new HttpLoggingInterceptor(message -> log.info(message));
        loggingIntercepter.setLevel(HttpLoggingInterceptor.Level.BODY);
        loggingIntercepter.redactHeader("Authorization");
        OkHttpClient okClient = new OkHttpClient.Builder()
                .addInterceptor(headerInterceptor)
                .addInterceptor(loggingIntercepter)
                .build();

        this.service = new RemoteDataSource().buildApi(UpholdService.class, baseUrl, okClient);
        this.config = config;
    }

    /**
     * Cheap: builds the HTTP client only. The encrypted prefs, whose key is a
     * 10,000-round PBKDF2 derivation, are built on first use by
     * {@link #getPrefs()}, so this is safe to call on the main thread.
     */
    public static UpholdClient init(Context context, String prefsEncryptionKey, UpholdConfig config) {
        instance = new UpholdClient(context, prefsEncryptionKey, config);
        return instance;
    }

    /**
     * The encrypted Uphold prefs, built on the first call. That call derives
     * the key (PBKDF2), which can take seconds on a slow device, so make it
     * from a background thread first (see the app's startup warm-up). A
     * caller that arrives while another thread is building them waits for
     * that build instead of deriving the key again.
     */
    SharedPreferences getPrefs() {
        synchronized (prefsLock) {
            if (prefs == null) {
                SharedPreferences built = prefsFactory.get();
                accessToken = built.getString(UPHOLD_ACCESS_TOKEN, null);
                if (accessToken == null && built.contains(UPHOLD_ACCESS_TOKEN)) {
                    // Stored but not decryptable: the key it was encrypted
                    // with is gone, so it can never be used. Remove it, so
                    // that hasStoredAccessToken() agrees with the token.
                    built.edit().remove(UPHOLD_ACCESS_TOKEN).apply();
                }
                prefs = built;
            }
            return prefs;
        }
    }

    /**
     * Whether an access token is stored, read without building the encrypted
     * prefs, so no key derivation: safe on the main thread. A token that
     * cannot be decrypted counts until the encrypted prefs are first built,
     * which removes it.
     */
    public boolean hasStoredAccessToken() {
        return rawPrefsFactory.get().contains(accessTokenPrefKey.get());
    }

    /**
     * The prefs file without decryption, for change listeners. Keys are
     * hashed ({@link SecurePreferences#hashPrefKey}) and values encrypted.
     */
    public SharedPreferences getRawPreferences() {
        return rawPrefsFactory.get();
    }

    /** Builds the encrypted prefs now. Call it off the main thread. */
    public void warmUpPrefs() {
        getPrefs();
    }

    String getAccessToken() {
        getPrefs();
        return accessToken;
    }

    void setAccessToken(String accessToken) {
        // Load first, or a later first load would overwrite this token with
        // the stored one.
        getPrefs();
        this.accessToken = accessToken;
    }

    @Deprecated(message = "Inject instead")
    public static UpholdClient getInstance() {
        if (instance == null) {
            throw new IllegalStateException("You must call UpholdClient#init() first");
        }
        return instance;
    }

    public void createDashWithdrawalTransaction(String amount, String address,
                                                final Callback<UpholdTransaction> callback) {
        HashMap<String, Object> body = new HashMap<>();
        HashMap<String, String> denomination = new HashMap<>();
        denomination.put("amount", amount);
        denomination.put("currency", "DASH");
        body.put("denomination", denomination);
        body.put("destination", address);

        service.createTransaction(dashCard.getId(), body).enqueue(new retrofit2.Callback<UpholdTransaction>() {
            @Override
            public void onResponse(Call<UpholdTransaction> call, Response<UpholdTransaction> response) {
                if (response.isSuccessful()) {
                    log.info("Transaction created successfully");
                    callback.onSuccess(response.body());
                } else {
                    log.info("Error creating transaction: " + response.message() + " code: " + response.code());
                    boolean otpRequired = OTP_REQUIRED_VALUE.equals(response.headers().get(OTP_REQUIRED_KEY));
                    callback.onError(new UpholdApiException(response), otpRequired);
                }
            }

            @Override
            public void onFailure(Call<UpholdTransaction> call, Throwable t) {
                log.info("Error creating transaction " + t.getMessage());
                callback.onError(new Exception(t), false);
            }
        });
    }

    public void commitTransaction(String txId, final Callback<Object> callback) {
        service.commitTransaction(dashCard.getId(), txId).enqueue(new retrofit2.Callback<Object>() {
            @Override
            public void onResponse(Call call, Response response) {
                if (response.isSuccessful()) {
                    log.info("Transaction committed successfully");
                    callback.onSuccess(null);
                    otpToken = null;
                } else {
                    log.info("Error committing transaction: " + response.message() + "code: " + response.code());
                    UpholdApiException upholdApiException = new UpholdApiException(response);
                    boolean otpRequired = OTP_REQUIRED_VALUE.equals(response.headers().get(OTP_REQUIRED_KEY));
                    //Check for invalid token error
                    if (!otpRequired && otpToken != null) {
                        otpRequired = upholdApiException.isTokenError();
                        otpToken = null;
                    }
                    callback.onError(upholdApiException, otpRequired);
                }
            }

            @Override
            public void onFailure(Call call, Throwable t) {
                log.error("Error committing transaction:" + t.getMessage());
                callback.onError(new Exception(t), false);
            }
        });
    }

    public void setOtpToken(String otpToken) {
        this.otpToken = otpToken;
    }

    public String getEncryptionKey() {
        return encryptionKey;
    }

    public UpholdCard getCurrentDashCard() {
        return dashCard;
    }

    public interface Callback<T> {
        void onSuccess(T data);

        void onError(Exception e, boolean otpRequired);
    }
}
