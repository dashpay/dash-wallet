# Consumer rules for :features:exploredash, applied when :wallet's release
# build runs R8.
-keepattributes Signature, InnerClasses, EnclosingMethod

# DashSpend gift-card providers (Gson): JSON keys are FIELD NAMES, so keep
# fields and constructors; class names may change. Retrofit service
# interfaces (CTXSpendApi, PiggyCardsApi, CardsRelayApi, ...) are covered by the Retrofit
# rules in wallet/proguard.cfg.
-keepclassmembers class org.dash.wallet.features.exploredash.data.dashspend.ctx.model.** {
    <fields>;
    <init>(...);
}
-keepclassmembers class org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.** {
    <fields>;
    <init>(...);
}
-keepclassmembers class org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.** {
    <fields>;
    <init>(...);
}
