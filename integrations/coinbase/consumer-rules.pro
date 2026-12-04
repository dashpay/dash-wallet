# Consumer rules for :integrations:coinbase, applied when :wallet's release
# build runs R8 (build.gradle: consumerProguardFiles "consumer-rules.pro").
-keepattributes Signature, InnerClasses, EnclosingMethod, Exceptions

# Gson models (Coinbase API responses, error bodies, the BaseIdForUSD cache
# file written by CustomCacheInterceptor): JSON keys are FIELD NAMES, so keep
# fields and constructors; class names may change. Retrofit service
# interfaces are covered by the Retrofit rules in wallet/proguard.cfg.
-keepclassmembers class org.dash.wallet.integrations.coinbase.model.** {
    <fields>;
    <init>(...);
}

-dontwarn com.squareup.okhttp.**
-dontwarn okio.**
-dontwarn javax.annotation.**
