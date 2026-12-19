#include <dlfcn.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

// int05 rs-platform-wallet-ffi/src/error.rs. The result is returned by value.
// SdkTxMetadataKeys checks the pinned AAR before loading this adapter.
typedef struct {
    int32_t code;
    char *message;
    uint32_t consensus_code;
    int32_t consensus_kind, payment_delivery;
    struct { uint8_t txid[32]; uint32_t vout; } held_asset_lock;
    bool retryable;
} PlatformWalletResult;

_Static_assert(sizeof(PlatformWalletResult) == 72, "int05 64-bit PlatformWalletFFIResult");

static PlatformWalletResult (*identity_path)(int32_t, uint32_t, uint32_t, char **);
static PlatformWalletResult (*wallet_id_from_mnemonic)(const char *, int32_t, uint8_t *);
static PlatformWalletResult (*derive_key)(const char *, const char *, int32_t, const char *,
                                         uint8_t *, uint8_t *, uint8_t *);
static void (*free_path)(char *);
static void (*free_result)(PlatformWalletResult *);

// Keep the library reference for the lifetime of these function pointers.
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm;
    (void)reserved;
    void *sdk = dlopen("libdash_sdk_jni.so", RTLD_NOW | RTLD_LOCAL);
    if (!sdk) return JNI_ERR;
    identity_path = dlsym(sdk, "platform_wallet_identity_authentication_path");
    wallet_id_from_mnemonic = dlsym(sdk, "platform_wallet_wallet_id_from_mnemonic");
    derive_key = dlsym(sdk, "platform_wallet_derive_ext_priv_key_from_mnemonic");
    free_path = dlsym(sdk, "platform_wallet_free_string");
    free_result = dlsym(sdk, "platform_wallet_ffi_result_free");
    if (!identity_path || !wallet_id_from_mnemonic || !derive_key || !free_path || !free_result) {
        dlclose(sdk);
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

static void wipe(void *buffer, size_t len) {
    volatile uint8_t *bytes = buffer;
    while (len--) *bytes++ = 0;
}

static void fail(JNIEnv *env, const char *message) {
    jclass error = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (error) (*env)->ThrowNew(env, error, message);
}

static bool checked(JNIEnv *env, PlatformWalletResult result, const char *operation) {
    int32_t code = result.code;
    free_result(&result);
    if (code == 0) return true;
    char message[96];
    snprintf(message, sizeof(message), "%s failed (Platform code %d)", operation, code);
    fail(env, message);
    return false;
}

// Same SDK callback and capacity as rs-unified-sdk-jni/src/mnemonic.rs.
// Scrub its JVM out-buffer even when a resolver throws after writing to it.
enum { MNEMONIC_CAPACITY = 1024 };
static bool resolve(JNIEnv *env, jobject resolver, jbyteArray wallet_id, char *mnemonic) {
    jclass type = (*env)->GetObjectClass(env, resolver);
    if (!type) return false;
    jmethodID method = (*env)->GetMethodID(env, type, "resolveMnemonicInto", "([B[B)I");
    if (!method) return false;
    const jsize capacity = MNEMONIC_CAPACITY - 1;
    jbyteArray out = (*env)->NewByteArray(env, capacity);
    if (!out) return false;
    jint len = (*env)->CallIntMethod(env, resolver, method, wallet_id, out);
    if (!(*env)->ExceptionCheck(env) && len > 0 && len <= capacity)
        (*env)->GetByteArrayRegion(env, out, 0, len, (jbyte *)mnemonic);
    jthrowable thrown = (*env)->ExceptionOccurred(env);
    if (thrown) (*env)->ExceptionClear(env);
    static const jbyte zeros[MNEMONIC_CAPACITY - 1] = {0};
    (*env)->SetByteArrayRegion(env, out, 0, capacity, zeros);
    if ((*env)->ExceptionCheck(env)) return false;
    if (thrown) {
        (*env)->Throw(env, thrown);
        return false;
    }
    if (len < 0) {
        char message[96];
        snprintf(message, sizeof(message), "Wallet mnemonic unavailable (SDK resolver code %d)", len);
        fail(env, message);
        return false;
    }
    if (len == 0 || len > capacity || memchr(mnemonic, 0, (size_t)len)) {
        fail(env, "Invalid mnemonic from SDK resolver");
        return false;
    }
    mnemonic[len] = 0;
    return true;
}

// Verify the resolved phrase belongs to the requested wallet before deriving a key for it.
static bool matches_wallet(JNIEnv *env, const char *mnemonic, jint network, const uint8_t *expected) {
    uint8_t actual[32];
    if (!checked(env, wallet_id_from_mnemonic(mnemonic, network, actual), "Wallet ID")) return false;
    if (memcmp(actual, expected, sizeof(actual)) == 0) return true;
    fail(env, "Resolved mnemonic belongs to a different wallet");
    return false;
}

JNIEXPORT void JNICALL
Java_de_schildbach_wallet_service_platform_sdk_SdkTxMetadataKeys_derive(
    JNIEnv *env, jobject self, jobject resolver, jbyteArray wallet_id, jint network,
    jint identity_index, jint key_index, jint encryption_index, jbyteArray out_key) {
    (void)self;
    uint8_t expected_id[32];
    (*env)->GetByteArrayRegion(env, wallet_id, 0, sizeof(expected_id), (jbyte *)expected_id);
    if ((*env)->ExceptionCheck(env)) return;
    char *parent = NULL;
    PlatformWalletResult result = identity_path(network, identity_index, key_index, &parent);
    if (!checked(env, result, "Identity authentication path")) return;
    if (!parent) {
        fail(env, "Platform returned an empty identity authentication path");
        return;
    }
    char path[192]; // Nine hardened uint31 children fit even at their maximum width.
    int length = snprintf(path, sizeof(path), "%s/32769'/%d'", parent, encryption_index);
    free_path(parent);
    if (length < 0 || (size_t)length >= sizeof(path)) {
        fail(env, "Invalid metadata derivation path length");
        return;
    }

    char mnemonic[MNEMONIC_CAPACITY] = {0};
    uint8_t secret[32] = {0}, chain_code[32] = {0};
    if (resolve(env, resolver, wallet_id, mnemonic) && matches_wallet(env, mnemonic, network, expected_id)) {
        result = derive_key(mnemonic, NULL, network, path, secret, chain_code, NULL);
        if (checked(env, result, "Metadata key derivation"))
            (*env)->SetByteArrayRegion(env, out_key, 0, sizeof(secret), (const jbyte *)secret);
    }
    wipe(mnemonic, sizeof(mnemonic));
    wipe(secret, sizeof(secret));
    wipe(chain_code, sizeof(chain_code));
}
