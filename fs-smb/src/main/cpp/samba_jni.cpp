#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern "C" {
#include "libsmb2/include/smb2/smb2.h"
#include "libsmb2/include/smb2/libsmb2.h"
#include "libsmb2/include/smb2/libsmb2-raw.h"
#include "libsmb2/include/smb2/libsmb2-share-enum.h"
}

#include <fcntl.h>
#include "smb_credentials.h"
#include "smb_copy.h"

#define TAG "TwigSmbJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)

// ── helpers ──────────────────────────────────────────────────────────────────

static const char* jstr(JNIEnv* env, jstring s) {
    return s ? env->GetStringUTFChars(s, nullptr) : nullptr;
}
static void reljstr(JNIEnv* env, jstring s, const char* c) {
    if (s && c) env->ReleaseStringUTFChars(s, c);
}

static bool setListEntry(JNIEnv* env, jobjectArray list, jsize index,
                         const char* name, const char* suffix) {
    size_t nameLength = strlen(name);
    size_t suffixBytes = strlen(suffix) + 1;
    if (nameLength > SIZE_MAX - suffixBytes) return false;
    auto* entry = static_cast<char*>(malloc(nameLength + suffixBytes));
    if (!entry) return false;
    memcpy(entry, name, nameLength);
    memcpy(entry + nameLength, suffix, suffixBytes);
    jstring javaEntry = env->NewStringUTF(entry);
    free(entry);
    if (!javaEntry) return false;
    env->SetObjectArrayElement(list, index, javaEntry);
    env->DeleteLocalRef(javaEntry);
    return !env->ExceptionCheck();
}

// ── connection lifecycle ──────────────────────────────────────────────────────

extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeConnect(
        JNIEnv* env, jobject /*thiz*/,
        jstring jHost, jstring jShare, jstring jUser, jstring jPass, jstring jDomain) {

    const char* host   = jstr(env, jHost);
    const char* share  = jstr(env, jShare);
    const char* user   = jstr(env, jUser);
    const char* pass   = jstr(env, jPass);
    const char* domain = jstr(env, jDomain);

    smb2_context* ctx = smb2_init_context();
    if (!ctx) {
        LOGE("smb2_init_context failed");
        reljstr(env, jHost, host); reljstr(env, jShare, share);
        reljstr(env, jUser, user); reljstr(env, jPass, pass);
        reljstr(env, jDomain, domain);
        return 0;
    }

    twig_smb_set_credentials(ctx, user, pass, domain);
    smb2_set_security_mode(ctx, SMB2_NEGOTIATE_SIGNING_ENABLED);

    int ret = smb2_connect_share(ctx, host, share, nullptr);
    reljstr(env, jHost, host); reljstr(env, jShare, share);
    reljstr(env, jUser, user); reljstr(env, jPass, pass);
    reljstr(env, jDomain, domain);

    if (ret < 0) {
        LOGE("smb2_connect_share failed: %s", smb2_get_error(ctx));
        smb2_destroy_context(ctx);
        return 0;
    }
    LOGI("Connected");
    return reinterpret_cast<jlong>(ctx);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeDisconnect(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    if (!handle) return;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    smb2_disconnect_share(ctx);
    smb2_destroy_context(ctx);
    LOGI("Disconnected");
}

// Hard destroy: only release the context (no logoff, no smb2_close), used for
// tearing down media-only connections at the end of their lifetime.
// Avoids the heap-corruption seen when wait_for_reply inside
// smb2_close / smb2_disconnect_share releases a stale reply pdu during teardown.
extern "C"
JNIEXPORT void JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeDestroy(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    if (!handle) return;
    smb2_destroy_context(reinterpret_cast<smb2_context*>(handle));
    LOGI("Destroyed (no logoff)");
}

extern "C"
JNIEXPORT jlongArray JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeStorageSpace(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jPath) {
    if (!handle) return nullptr;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);
    if (!path) return nullptr;
    struct smb2_statvfs st = {};
    int rc = smb2_statvfs(ctx, path, &st);
    reljstr(env, jPath, path);
    if (rc < 0 || st.f_frsize == 0 || st.f_bavail > st.f_blocks ||
        st.f_blocks > INT64_MAX / st.f_frsize) return nullptr;
    jlong values[2] = {static_cast<jlong>(st.f_bavail * st.f_frsize),
                       static_cast<jlong>(st.f_blocks * st.f_frsize)};
    jlongArray result = env->NewLongArray(2);
    if (result) env->SetLongArrayRegion(result, 0, 2, values);
    return result;
}

// ── directory listing ─────────────────────────────────────────────────────────
// Each entry encoded as "name\tisDir\tsize\tmtime" (\t = 0x09; file names almost never contain one).

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeListDirectory(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jPath) {

    if (!handle) return nullptr;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);

    smb2dir* dir = smb2_opendir(ctx, path ? path : "");
    reljstr(env, jPath, path);
    if (!dir) {
        LOGE("smb2_opendir failed: %s", smb2_get_error(ctx));
        return nullptr;
    }

    int count = 0;
    smb2dirent* ent;
    while ((ent = smb2_readdir(ctx, dir)) != nullptr) {
        if (strcmp(ent->name, ".") == 0 || strcmp(ent->name, "..") == 0) continue;
        count++;
    }
    smb2_rewinddir(ctx, dir);

    jclass strClass = env->FindClass("java/lang/String");
    jobjectArray result = strClass ? env->NewObjectArray(count, strClass, nullptr) : nullptr;

    int idx = 0;
    while (result && (ent = smb2_readdir(ctx, dir)) != nullptr) {
        if (strcmp(ent->name, ".") == 0 || strcmp(ent->name, "..") == 0) continue;
        bool isDir = (ent->st.smb2_type == SMB2_TYPE_DIRECTORY);

        // Three tabs, a directory flag and two decimal uint64_t fields.
        char suffix[64];
        snprintf(suffix, sizeof(suffix), "\t%c\t%llu\t%llu", isDir ? '1' : '0',
                 (unsigned long long) ent->st.smb2_size,
                 (unsigned long long) ent->st.smb2_mtime);
        if (!setListEntry(env, result, idx++, ent->name, suffix)) result = nullptr;
    }

    smb2_closedir(ctx, dir);
    return result;
}

// ── read ──────────────────────────────────────────────────────────────────────

extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeOpenFile(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jPath) {
    if (!handle) return 0;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);
    smb2fh* fh = smb2_open(ctx, path, O_RDONLY);
    reljstr(env, jPath, path);
    if (!fh) { LOGE("smb2_open(r) failed: %s", smb2_get_error(ctx)); return 0; }
    return reinterpret_cast<jlong>(fh);
}

extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeGetFileSize(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jlong fhHandle) {
    if (!handle || !fhHandle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    auto* fh  = reinterpret_cast<smb2fh*>(fhHandle);
    struct smb2_stat_64 st{};
    if (smb2_fstat(ctx, fh, &st) < 0) return -1;
    return static_cast<jlong>(st.smb2_size);
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeReadFile(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jlong fhHandle,
        jbyteArray jBuf, jint offset, jint length) {
    if (!handle || !fhHandle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    auto* fh  = reinterpret_cast<smb2fh*>(fhHandle);
    if (length <= 0) return 0;
    // Let libsmb2 write into a native buffer (its reply iovector points straight
    // at this pointer) and copy back into the Java array afterwards — avoids the
    // heap-interaction issues that arise when it writes into the JVM-side copy
    // that GetByteArrayElements may return.
    auto* tmp = static_cast<uint8_t*>(malloc(static_cast<size_t>(length)));
    if (!tmp) return -1;
    int n = smb2_read(ctx, fh, tmp, static_cast<uint32_t>(length));
    if (n > 0) env->SetByteArrayRegion(jBuf, offset, n, reinterpret_cast<const jbyte*>(tmp));
    free(tmp);
    if (n < 0) LOGE("smb2_read failed: %s", smb2_get_error(ctx));
    return n;
}

// ── Positioned read (pread): used by media random-seek so we don't pay O(n)
//   re-downloads to skip ───────────────────────────────────────────────────────

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativePread(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jlong fhHandle,
        jlong offset, jbyteArray jBuf, jint bufOffset, jint length) {
    if (!handle || !fhHandle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    auto* fh  = reinterpret_cast<smb2fh*>(fhHandle);
    if (length <= 0) return 0;
    auto* tmp = static_cast<uint8_t*>(malloc(static_cast<size_t>(length)));
    if (!tmp) return -1;
    int n = smb2_pread(ctx, fh, tmp,
                       static_cast<uint32_t>(length), static_cast<uint64_t>(offset));
    if (n > 0) env->SetByteArrayRegion(jBuf, bufOffset, n, reinterpret_cast<const jbyte*>(tmp));
    free(tmp);
    if (n < 0) LOGE("smb2_pread failed: %s", smb2_get_error(ctx));
    return n;
}

// Dedicated editor handles: no truncation, no append flag, and no reconnect/replay.
extern "C" JNIEXPORT jlong JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeOpenEdit(JNIEnv* env, jobject, jlong handle, jstring jPath) {
    if (!handle) return 0;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);
    smb2fh* fh = smb2_open(ctx, path, O_RDWR);
    reljstr(env, jPath, path);
    return reinterpret_cast<jlong>(fh);
}
extern "C" JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativePwrite(JNIEnv* env, jobject, jlong handle, jlong fhHandle,
        jlong position, jbyteArray jBuf, jint offset, jint length) {
    if (!handle || !fhHandle || position < 0 || length < 0) return -1;
    auto* data = static_cast<uint8_t*>(malloc(static_cast<size_t>(length)));
    if (!data) return -1;
    env->GetByteArrayRegion(jBuf, offset, length, reinterpret_cast<jbyte*>(data));
    if (env->ExceptionCheck()) { free(data); return -1; }
    int result = smb2_pwrite(reinterpret_cast<smb2_context*>(handle), reinterpret_cast<smb2fh*>(fhHandle),
        data, static_cast<uint32_t>(length), static_cast<uint64_t>(position));
    free(data);
    return result;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeFtruncate(JNIEnv*, jobject, jlong handle, jlong fhHandle, jlong size) {
    if (!handle || !fhHandle || size < 0) return -1;
    return smb2_ftruncate(reinterpret_cast<smb2_context*>(handle), reinterpret_cast<smb2fh*>(fhHandle), static_cast<uint64_t>(size));
}
extern "C" JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeFsync(JNIEnv*, jobject, jlong handle, jlong fhHandle) {
    if (!handle || !fhHandle) return -1;
    return smb2_fsync(reinterpret_cast<smb2_context*>(handle), reinterpret_cast<smb2fh*>(fhHandle));
}
extern "C" JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeCloseEdit(JNIEnv*, jobject, jlong handle, jlong fhHandle) {
    if (!handle || !fhHandle) return -1;
    return smb2_close(reinterpret_cast<smb2_context*>(handle), reinterpret_cast<smb2fh*>(fhHandle));
}

// ── write ───────────────────────────────────────────────────────────────────

extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeOpenWrite(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jPath, jboolean append) {
    if (!handle) return 0;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);
    smb2fh* fh = smb2_open(ctx, path, O_WRONLY | (append ? 0 : (O_CREAT | O_TRUNC)));
    reljstr(env, jPath, path);
    if (!fh) { LOGE("smb2_open(w) failed: %s", smb2_get_error(ctx)); return 0; }
    if (append && smb2_lseek(ctx, fh, 0, SEEK_END, nullptr) < 0) {
        smb2_close(ctx, fh);
        return 0;
    }
    return reinterpret_cast<jlong>(fh);
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeWriteFile(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jlong fhHandle,
        jbyteArray jBuf, jint offset, jint length) {
    if (!handle || !fhHandle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    auto* fh  = reinterpret_cast<smb2fh*>(fhHandle);
    jbyte* buf = env->GetByteArrayElements(jBuf, nullptr);
    int n = smb2_write(ctx, fh, reinterpret_cast<uint8_t*>(buf + offset),
                       static_cast<uint32_t>(length));
    env->ReleaseByteArrayElements(jBuf, buf, JNI_ABORT);
    if (n < 0) LOGE("smb2_write failed: %s", smb2_get_error(ctx));
    return n;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeCloseFile(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jlong fhHandle) {
    if (!handle || !fhHandle) return;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    auto* fh  = reinterpret_cast<smb2fh*>(fhHandle);
    smb2_close(ctx, fh);
}

// ── mutating ops ──────────────────────────────────────────────────────────────

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeMkdir(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jPath) {
    if (!handle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);
    int ret = smb2_mkdir(ctx, path);
    reljstr(env, jPath, path);
    return ret;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeDelete(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jPath, jboolean isDir) {
    if (!handle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* path = jstr(env, jPath);
    int ret = isDir ? smb2_rmdir(ctx, path) : smb2_unlink(ctx, path);
    reljstr(env, jPath, path);
    return ret;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeRename(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jFrom, jstring jTo) {
    if (!handle) return -1;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* from = jstr(env, jFrom);
    const char* to   = jstr(env, jTo);
    int ret = smb2_rename(ctx, from, to);
    reljstr(env, jFrom, from); reljstr(env, jTo, to);
    return ret;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeMove(
        JNIEnv* env, jobject, jlong handle, jstring jFrom, jstring jTo) {
    const char* from = jstr(env, jFrom);
    const char* to = env->ExceptionCheck() ? nullptr : jstr(env, jTo);
    int result = from && to ? twig_smb_move(reinterpret_cast<smb2_context*>(handle), from, to) : -1;
    reljstr(env, jFrom, from);
    reljstr(env, jTo, to);
    return result;
}

extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeOpenCopyTarget(
        JNIEnv* env, jobject, jlong handle, jstring jPath, jboolean create) {
    const char* path = jstr(env, jPath);
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    auto* target = path ? smb2_open(ctx, path, O_WRONLY | (create ? O_CREAT : 0)) : nullptr;
    reljstr(env, jPath, path);
    return reinterpret_cast<jlong>(target);
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeResumeKey(
        JNIEnv* env, jobject, jlong handle, jlong source, jbyteArray key) {
    uint8_t bytes[24];
    int result = twig_smb_resume_key(reinterpret_cast<smb2_context*>(handle),
                                     reinterpret_cast<smb2fh*>(source), bytes);
    if (!result) env->SetByteArrayRegion(key, 0, sizeof(bytes), reinterpret_cast<const jbyte*>(bytes));
    return result;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeMaxCopyBytes(JNIEnv*, jobject) {
    return TWIG_SMB_MAX_COPY_BYTES;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeCopyRange(
        JNIEnv* env, jobject, jlong handle, jlong target, jbyteArray key, jlong offset, jint length) {
    uint8_t bytes[24];
    env->GetByteArrayRegion(key, 0, sizeof(bytes), reinterpret_cast<jbyte*>(bytes));
    if (env->ExceptionCheck()) return -1;
    return twig_smb_copy_range(reinterpret_cast<smb2_context*>(handle),
                               reinterpret_cast<smb2fh*>(target), bytes, offset, length);
}

// ── share enumeration (srvsvc NetrShareEnum) ─────────────────────────────────
// Only works on a context connected to IPC$ (see NativeSmbClient.listShares).
// Each entry encoded as "name\ttype"; the type bits are interpreted in Kotlin.

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeListShares(
        JNIEnv* env, jobject /*thiz*/, jlong handle) {

    if (!handle) return nullptr;
    auto* ctx = reinterpret_cast<smb2_context*>(handle);

    struct smb2_share_enum_reply* rep = smb2_share_enum_sync(ctx, SMB2_SHARE_INFO_1);
    if (!rep) {
        LOGE("smb2_share_enum_sync failed: %s", smb2_get_error(ctx));
        return nullptr;
    }

    uint32_t count = rep->share_info.info_1 ? rep->entries_read : 0;

    jclass strClass = env->FindClass("java/lang/String");
    jobjectArray result = strClass ? env->NewObjectArray((jsize) count, strClass, nullptr) : nullptr;

    for (uint32_t i = 0; result && i < count; i++) {
        struct smb2_share_info_1* si = &rep->share_info.info_1[i];
        char suffix[32];
        snprintf(suffix, sizeof(suffix), "\t%u", (unsigned) si->type);
        if (!setListEntry(env, result, (jsize) i, si->netname ? si->netname : "", suffix))
            result = nullptr;
    }

    smb2_free_data(ctx, rep);
    return result;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeGetLastError(
        JNIEnv* env, jobject /*thiz*/, jlong handle) {
    if (!handle) return env->NewStringUTF("no context");
    auto* ctx = reinterpret_cast<smb2_context*>(handle);
    const char* err = smb2_get_error(ctx);
    return env->NewStringUTF(err ? err : "");
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_twig_fs_smb_NativeSmbClient_nativeDialect(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    if (!handle) return 0;
    return (jint) smb2_get_dialect(reinterpret_cast<smb2_context*>(handle));
}
