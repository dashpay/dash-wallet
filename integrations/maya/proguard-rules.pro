# Consumer rules for :integrations:maya, applied when :wallet's release build
# runs R8.
#
# Preserve generic type signatures so Gson can resolve element types of
# generic fields (e.g. List<SwapKitPoolSnapshot>). Without this R8 strips the
# Signature attribute and Gson deserializes such fields into LinkedTreeMaps,
# causing ClassCastException when the typed elements are accessed.
-keepattributes Signature, InnerClasses, EnclosingMethod

# Gson maps JSON keys to FIELD NAMES (not every field has @SerializedName) and
# creates the objects through their constructors, so keep both. Class names
# may be shrunk/obfuscated; Gson never looks them up.
-keepclassmembers class org.dash.wallet.integrations.maya.model.** {
    <fields>;
    <init>(...);
}
-keepclassmembers class org.dash.wallet.integrations.maya.swapkit.model.** {
    <fields>;
    <init>(...);
}

# Snapshot models persisted/restored via Gson (MayaConfig, one per swap
# direction) are private TOP-LEVEL classes declared in SwapKitApiAggregator.kt
# (package swapkit, not swapkit.model). Their field names are the keys of JSON
# already stored by earlier versions, so they must not change.
-keepclassmembers class org.dash.wallet.integrations.maya.swapkit.SwapKitSnapshot,
                        org.dash.wallet.integrations.maya.swapkit.SwapKitPoolSnapshot {
    <fields>;
    <init>(...);
}
