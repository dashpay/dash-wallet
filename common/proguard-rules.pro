# Consumer rules for :common, applied when :wallet's release build runs R8.
#
# *Annotation* + Kotlin metadata are load-bearing for consumers of the
# RELEASE variant: :wallet's Room KSP reads @Entity/@PrimaryKey and Kotlin
# constructor metadata off these classes (ExchangeRate, BlockchainState,
# TransactionMetadata …).
#
# MO-1133: the old library-style keep of every public class and interface in
# org.dash.wallet.common.** is gone. :common is shrunk and optimized with the
# rest of the app; nothing here is looked up by name (Gson is only used for
# Map/TypeToken parsing, covered in wallet/proguard.cfg), and class names stay
# readable through wallet/proguard.cfg's -keepnames org.dash.wallet.**.
-keepattributes Exceptions, InnerClasses, *Annotation*, Signature
-keep class kotlin.Metadata
-dontwarn java.lang.invoke.StringConcatFactory

# Java-serialized money/payment types (Coin, Fiat, ExchangeRate, PaymentProtocol
# ...) have no serialVersionUID, so the JVM computes it from their non-private
# members. 12.0.2's rule kept EVERY public/protected member of common's public
# classes, used or not; keep exactly that set for the Serializable ones so the
# computed UID, and with it saved state restored across the upgrade, matches.
# (wallet/proguard.cfg additionally keeps their member names unoptimized.)
-keepclassmembers public class org.dash.wallet.common.** implements java.io.Serializable {
    public protected *;
}
