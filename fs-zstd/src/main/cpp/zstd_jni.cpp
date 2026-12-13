#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "zstd.h"

namespace {
constexpr size_t kUnknownOutputLimit = 64U * 1024U * 1024U;

class ByteArrayElements {
public:
    ByteArrayElements(JNIEnv* env, jbyteArray array)
        : env_(env), array_(array), data_(env->GetByteArrayElements(array, nullptr)) {}
    ~ByteArrayElements() { if (data_) env_->ReleaseByteArrayElements(array_, data_, mode_); }
    jbyte* get() const { return data_; }
    void commit() { mode_ = 0; }
    ByteArrayElements(const ByteArrayElements&) = delete;
    ByteArrayElements& operator=(const ByteArrayElements&) = delete;
private:
    JNIEnv* env_;
    jbyteArray array_;
    jbyte* data_;
    jint mode_ = JNI_ABORT;
};

struct UnknownOutput {
    ZSTD_DStream* stream = ZSTD_createDStream();
    jbyte* data = nullptr;

    UnknownOutput() = default;
    ~UnknownOutput() {
        ZSTD_freeDStream(stream);
        free(data);
    }
    UnknownOutput(const UnknownOutput&) = delete;
    UnknownOutput& operator=(const UnknownOutput&) = delete;
};

jbyteArray decompressUnknown(JNIEnv* env, const jbyte* input, size_t length) {
    UnknownOutput result;
    if (!result.stream ||
        ZSTD_isError(ZSTD_DCtx_setParameter(result.stream, ZSTD_d_windowLogMax, 26)))
        return nullptr;
    ZSTD_inBuffer in = {input, length, 0};
    jbyte chunk[64 * 1024];
    size_t size = 0;
    size_t capacity = 0;
    size_t remaining = 1;
    while (in.pos < in.size || remaining != 0) {
        // One extra byte detects output exceeding the cap, including exactly-at-cap frames.
        size_t available = kUnknownOutputLimit - size;
        size_t chunkCapacity = available < sizeof(chunk) ? available + 1 : sizeof(chunk);
        ZSTD_outBuffer out = {chunk, chunkCapacity, 0};
        size_t before = in.pos;
        remaining = ZSTD_decompressStream(result.stream, &out, &in);
        if (ZSTD_isError(remaining) || out.pos > available) return nullptr;
        if (in.pos == before && out.pos == 0) return nullptr;
        if (out.pos == 0) continue;

        size_t needed = size + out.pos;
        if (needed > capacity) {
            // Match geometric growth while keeping allocated output within the cap.
            size_t grown = capacity <= kUnknownOutputLimit / 2
                ? capacity * 2 : kUnknownOutputLimit;
            size_t newCapacity = grown < needed ? needed : grown;
            auto* data = static_cast<jbyte*>(realloc(result.data, newCapacity));
            if (!data) return nullptr;
            result.data = data;
            capacity = newCapacity;
        }
        memcpy(result.data + size, chunk, out.pos);
        size = needed;
    }
    jbyteArray out = env->NewByteArray(static_cast<jsize>(size));
    if (!out) return nullptr;
    if (size != 0) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(size), result.data);
        if (env->ExceptionCheck()) return nullptr;
    }
    return out;
}
} // namespace

// Java: com.twig.fs.zstd.NativeZstd.nativeDecompress(byte[] input, int expectedSize) -> byte[]?
// expectedSize >= 0 is used as the output length (pack blob, where the index already
// knows the original length); -1 reads it from the frame header.
extern "C"
JNIEXPORT jbyteArray JNICALL
Java_com_twig_fs_zstd_NativeZstd_nativeDecompress(
        JNIEnv* env, jobject /*thiz*/, jbyteArray input, jint expectedSize) {

    if (!input || env->ExceptionCheck()) return nullptr;
    jsize len = env->GetArrayLength(input);
    if (env->ExceptionCheck() || len == 0) return nullptr;
    ByteArrayElements in(env, input);
    if (!in.get()) return nullptr;
    unsigned long long outSize = expectedSize >= 0
        ? static_cast<unsigned long long>(expectedSize)
        : ZSTD_getFrameContentSize(in.get(), static_cast<size_t>(len));
    if (outSize == ZSTD_CONTENTSIZE_ERROR) return nullptr;
    if (outSize == ZSTD_CONTENTSIZE_UNKNOWN)
        return decompressUnknown(env, in.get(), static_cast<size_t>(len));
    if (outSize > static_cast<unsigned long long>(INT32_MAX))
        return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(outSize));
    if (!out) return nullptr;
    ByteArrayElements outBuf(env, out);
    if (!outBuf.get()) return nullptr;
    size_t r = ZSTD_decompress(outBuf.get(), static_cast<size_t>(outSize),
                               in.get(), static_cast<size_t>(len));
    if (ZSTD_isError(r) || r != outSize) return nullptr;
    outBuf.commit();
    return out;
}

// ---- Streaming decompression (com.twig.fs.zstd.ZstdInputStream) ----
// Whole-buffer decompression ([nativeDecompress]) requires the source to fit in
// memory at once — files inside archives can't be read that way: a .tar.zst may
// decompress to several GB. This exposes the ZSTD_decompressStream trio, driven
// by the Kotlin side using InputStream semantics.
//
// Concatenated frames (`cat a.zst b.zst`) work naturally: after one frame is
// drained, the DStream just keeps reading the next frame from the same context,
// the caller doesn't need to be aware of the boundary.

extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_zstd_ZstdInputStream_nativeCreate(JNIEnv* /*env*/, jclass /*clazz*/) {
    return (jlong) (uintptr_t) ZSTD_createDStream();
}

extern "C"
JNIEXPORT void JNICALL
Java_com_twig_fs_zstd_ZstdInputStream_nativeFree(JNIEnv* /*env*/, jclass /*clazz*/, jlong ctx) {
    if (ctx) ZSTD_freeDStream((ZSTD_DStream*) (uintptr_t) ctx);
}

// Returns (consumed << 32) | frame-complete bit 31 | produced; -1 on error.
// Both counts are bounded by the buffer size (far below 2^31), so packing them
// into a single jlong saves one cross-language allocation per call — this is
// the decompression hot path, called once per chunk read.
extern "C"
JNIEXPORT jlong JNICALL
Java_com_twig_fs_zstd_ZstdInputStream_nativeDecompress(
        JNIEnv* env, jclass /*clazz*/, jlong ctx,
        jbyteArray src, jint srcOff, jint srcLen,
        jbyteArray dst, jint dstOff, jint dstLen) {

    ZSTD_DStream* zds = (ZSTD_DStream*) (uintptr_t) ctx;
    if (!zds || !src || !dst || env->ExceptionCheck()) return -1;
    jsize srcSize = env->GetArrayLength(src);
    jsize dstSize = env->GetArrayLength(dst);
    if (env->ExceptionCheck() || srcOff < 0 || srcLen < 0 || dstOff < 0 || dstLen < 0 ||
        srcOff > srcSize || srcLen > srcSize - srcOff ||
        dstOff > dstSize || dstLen > dstSize - dstOff) return -1;

    jbyte* in = env->GetByteArrayElements(src, nullptr);
    if (!in) return -1;
    jbyte* out = env->GetByteArrayElements(dst, nullptr);
    if (!out) {
        env->ReleaseByteArrayElements(src, in, JNI_ABORT);
        return -1;
    }

    ZSTD_inBuffer inBuf = { in + srcOff, (size_t) srcLen, 0 };
    ZSTD_outBuffer outBuf = { out + dstOff, (size_t) dstLen, 0 };
    size_t r = ZSTD_decompressStream(zds, &outBuf, &inBuf);

    env->ReleaseByteArrayElements(src, in, JNI_ABORT);
    // Output buffer must be written back to the Java heap (mode 0); input is
    // read-only, JNI_ABORT saves a copy-back
    env->ReleaseByteArrayElements(dst, out, 0);

    if (ZSTD_isError(r)) return -1;
    return ((jlong) inBuf.pos << 32) | (r == 0 ? (1LL << 31) : 0) | (jlong) outBuf.pos;
}
