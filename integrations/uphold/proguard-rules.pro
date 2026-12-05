# Consumer rules for :integrations:uphold (Uphold + Topper), applied when
# :wallet's release build runs R8.
-keepattributes Exceptions, InnerClasses, Signature

# Gson models (Uphold API, Topper supported assets/payment methods): JSON keys
# are FIELD NAMES, so keep fields and constructors; class names may change.
-keepclassmembers class org.dash.wallet.integrations.uphold.data.** {
    <fields>;
    <init>(...);
}

#OkHttp
-dontwarn com.squareup.okhttp.**
-dontnote com.squareup.okhttp.internal.Platform
-dontwarn okio.**

# Retrofit (service-interface rules are in wallet/proguard.cfg)
-dontnote retrofit2.Platform
-dontwarn retrofit2.Platform$Java8

# Spongy Castle: TopperClient registers its BouncyCastleProvider, which maps
# every algorithm to an implementation CLASS NAME string, so keep it whole.
-keep class org.spongycastle.** { *; }
-dontwarn org.spongycastle.**
-keep class com.madgag.spongycastle.** { *; }
-dontwarn com.madgag.spongycastle.**
