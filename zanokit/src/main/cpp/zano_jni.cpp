#include <jni.h>
#include <android/log.h>
#include <string>
#include <cstring>
#include <cstdlib>

#define LOG_TAG "ZanoKit"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifdef ZANO_LIBS_AVAILABLE
#include "wallet2_api_c.h"
#endif

// Helper: convert jstring to std::string
static std::string jstring_to_string(JNIEnv *env, jstring jstr) {
    if (!jstr) return "";
    const char *chars = env->GetStringUTFChars(jstr, nullptr);
    std::string result(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return result;
}

// Helper: convert const char* result from Zano C API to jstring, then free the pointer
static jstring result_to_jstring(JNIEnv *env, const char *result) {
    if (!result) return env->NewStringUTF("");
    jstring jstr = env->NewStringUTF(result);
#ifdef ZANO_LIBS_AVAILABLE
    ZANO_free((void*)result);
#endif
    return jstr;
}

extern "C" {

// ----- Library lifecycle -----

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_init2(
        JNIEnv *env, jobject, jstring jIp, jstring jPort, jstring jWorkingDir, jint logLevel) {
    LOGI("init2 called");
#ifdef ZANO_LIBS_AVAILABLE
    auto ip = jstring_to_string(env, jIp);
    auto port = jstring_to_string(env, jPort);
    auto dir = jstring_to_string(env, jWorkingDir);
    return result_to_jstring(env, ZANO_PlainWallet_init2(ip.c_str(), port.c_str(), dir.c_str(), logLevel));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT void JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_setSocksProxy(
        JNIEnv *env, jobject, jstring jHost, jint port) {
#ifdef ZANO_LIBS_AVAILABLE
    auto host = jstring_to_string(env, jHost);
    ZANO_PlainWallet_setSocksProxy(host.c_str(), static_cast<uint16_t>(port));
#endif
}

JNIEXPORT void JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_deinit(JNIEnv *env, jobject) {
    LOGI("deinit called");
#ifdef ZANO_LIBS_AVAILABLE
    ZANO_PlainWallet_deinit();
#endif
}

// ----- Wallet file operations -----

JNIEXPORT jboolean JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_isWalletExist(JNIEnv *env, jobject, jstring jPath) {
#ifdef ZANO_LIBS_AVAILABLE
    return (jboolean) ZANO_PlainWallet_isWalletExist(jstring_to_string(env, jPath).c_str());
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_openWallet(JNIEnv *env, jobject, jstring jPath, jstring jPassword) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_open(
            jstring_to_string(env, jPath).c_str(),
            jstring_to_string(env, jPassword).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_restoreWallet(
        JNIEnv *env, jobject, jstring jSeed, jstring jPath, jstring jPassword, jstring jSeedPassword) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_restore(
            jstring_to_string(env, jSeed).c_str(),
            jstring_to_string(env, jPath).c_str(),
            jstring_to_string(env, jPassword).c_str(),
            jstring_to_string(env, jSeedPassword).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_closeWallet(JNIEnv *env, jobject, jlong walletId) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_closeWallet((int64_t) walletId));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_generateWallet(JNIEnv *env, jobject, jstring jPath, jstring jPassword) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_generate(
            jstring_to_string(env, jPath).c_str(),
            jstring_to_string(env, jPassword).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

// ----- Core wallet operations -----

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_invoke(JNIEnv *env, jobject, jlong walletId, jstring jParams) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_invoke(
            (int64_t) walletId,
            jstring_to_string(env, jParams).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getWalletStatus(JNIEnv *env, jobject, jlong walletId) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_getWalletStatus((int64_t) walletId));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_syncCall(
        JNIEnv *env, jobject, jstring jMethod, jlong instanceId, jstring jParams) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_syncCall(
            jstring_to_string(env, jMethod).c_str(),
            (uint64_t) instanceId,
            jstring_to_string(env, jParams).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

// ----- Static utilities -----

JNIEXPORT jlong JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getCurrentTxFee(JNIEnv *env, jobject, jlong priority) {
#ifdef ZANO_LIBS_AVAILABLE
    return (jlong) ZANO_PlainWallet_getCurrentTxFee((uint64_t) priority);
#else
    return 10000000000LL; // stub: 0.01 ZANO
#endif
}

JNIEXPORT jlong JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getTimestampFromWord(JNIEnv *env, jobject, jstring jWord) {
#ifdef ZANO_LIBS_AVAILABLE
    bool passwordUsed = false;
    return (jlong) ZANO_getTimestampFromWord(jstring_to_string(env, jWord).c_str(), &passwordUsed);
#else
    return 0L;
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_generateAddress(JNIEnv *env, jobject, jstring jSeed, jstring jSeedPassword) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_generateAddress(
            jstring_to_string(env, jSeed).c_str(),
            jstring_to_string(env, jSeedPassword).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_generateAddressFromDerivation(
        JNIEnv *env, jobject, jstring jDerivationHex, jboolean isAuditable) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_generateAddressFromDerivation(
            jstring_to_string(env, jDerivationHex).c_str(),
            (bool) isAuditable));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

// The secret derivation comes as bytes, which the caller can wipe, and is turned into the
// text the engine takes here. The copy made here is wiped before it is freed; the engine
// wipes its own.
namespace {
struct SecretHex {
    std::string hex;

    SecretHex(JNIEnv *env, jbyteArray jSecret) {
        static const char digits[] = "0123456789abcdef";
        if (!jSecret) return;
        jsize length = env->GetArrayLength(jSecret);
        jbyte *bytes = env->GetByteArrayElements(jSecret, nullptr);
        if (!bytes) return;
        hex.reserve(static_cast<size_t>(length) * 2);
        for (jsize i = 0; i < length; ++i) {
            auto b = static_cast<unsigned char>(bytes[i]);
            hex.push_back(digits[b >> 4]);
            hex.push_back(digits[b & 0x0f]);
        }
        // JNI_ABORT: nothing to copy back; a copy the VM made is freed
        env->ReleaseByteArrayElements(jSecret, bytes, JNI_ABORT);
    }

    ~SecretHex() {
        volatile char *p = hex.empty() ? nullptr : &hex[0];
        for (size_t i = 0; i < hex.size(); ++i) p[i] = 0;
    }
};
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getTrackingSeed(
        JNIEnv *env, jobject, jbyteArray jSecret, jboolean isAuditable, jlong creationTimestamp) {
#ifdef ZANO_LIBS_AVAILABLE
    SecretHex secret(env, jSecret);
    return result_to_jstring(env, ZANO_getTrackingSeedFromDerivation(
            secret.hex.c_str(), (bool) isAuditable, static_cast<uint64_t>(creationTimestamp)));
#else
    return env->NewStringUTF("ERROR:ZANO_libs_not_linked");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_signTransfer(
        JNIEnv *env, jobject, jbyteArray jSecret, jboolean isAuditable, jstring jUnsignedHex) {
#ifdef ZANO_LIBS_AVAILABLE
    SecretHex secret(env, jSecret);
    return result_to_jstring(env, ZANO_signTransfer(
            secret.hex.c_str(), (bool) isAuditable, jstring_to_string(env, jUnsignedHex).c_str()));
#else
    return env->NewStringUTF("ERROR:ZANO_libs_not_linked");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_restoreKeyImages(
        JNIEnv *env, jobject, jbyteArray jSecret, jboolean isAuditable, jstring jPath, jstring jPassword) {
#ifdef ZANO_LIBS_AVAILABLE
    SecretHex secret(env, jSecret);
    return result_to_jstring(env, ZANO_restoreKeyImages(
            secret.hex.c_str(), (bool) isAuditable,
            jstring_to_string(env, jPath).c_str(), jstring_to_string(env, jPassword).c_str()));
#else
    return env->NewStringUTF("ERROR:ZANO_libs_not_linked");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getAddressInfo(JNIEnv *env, jobject, jstring jAddress) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_getAddressInfo(jstring_to_string(env, jAddress).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getVersion(JNIEnv *env, jobject) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_getVersion());
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_resetWalletPassword(JNIEnv *env, jobject, jlong walletId, jstring jPassword) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_resetWalletPassword(
            (int64_t) walletId,
            jstring_to_string(env, jPassword).c_str()));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

JNIEXPORT jstring JNICALL
Java_io_horizontalsystems_zanokit_ZanoNative_getWalletInfo(JNIEnv *env, jobject, jlong walletId) {
#ifdef ZANO_LIBS_AVAILABLE
    return result_to_jstring(env, ZANO_PlainWallet_getWalletInfo((int64_t) walletId));
#else
    return env->NewStringUTF("{\"stub\":\"ZANO_libs_not_linked\"}");
#endif
}

} // extern "C"
