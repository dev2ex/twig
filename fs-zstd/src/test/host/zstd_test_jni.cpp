#include <jni.h>
#include <vector>
#include <zstd.h>

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_twig_fs_zstd_NativeZstd_nativeDecompress(JNIEnv*, jobject, jbyteArray, jint);

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_twig_fs_zstd_NativeZstdHostTest_decompress(JNIEnv* env, jclass, jbyteArray in, jint size) {
    return Java_com_twig_fs_zstd_NativeZstd_nativeDecompress(env, nullptr, in, size);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_twig_fs_zstd_NativeZstdHostTest_compress(JNIEnv* env, jclass, jbyteArray input, jboolean known) {
    jsize size = env->GetArrayLength(input);
    std::vector<jbyte> data(size);
    env->GetByteArrayRegion(input, 0, size, data.data());
    std::vector<char> compressed(ZSTD_compressBound(size));
    ZSTD_CCtx* ctx = ZSTD_createCCtx();
    if (!ctx) return nullptr;
    size_t parameter = ZSTD_CCtx_setParameter(ctx, ZSTD_c_contentSizeFlag, known ? 1 : 0);
    size_t result = ZSTD_isError(parameter) ? parameter :
        ZSTD_compress2(ctx, compressed.data(), compressed.size(), data.data(), data.size());
    ZSTD_freeCCtx(ctx);
    if (ZSTD_isError(result)) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(result));
    if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(result),
                                     reinterpret_cast<const jbyte*>(compressed.data()));
    return out;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_twig_fs_zstd_NativeZstdHostTest_largeWindowFrame(JNIEnv* env, jclass) {
    // Unknown content size, window descriptor 0x90 = 128 MiB, empty last block.
    const jbyte bytes[] = {0x28, static_cast<jbyte>(0xb5), 0x2f, static_cast<jbyte>(0xfd),
                           0, static_cast<jbyte>(0x90), 1, 0, 0};
    jbyteArray out = env->NewByteArray(sizeof(bytes));
    if (out) env->SetByteArrayRegion(out, 0, sizeof(bytes), bytes);
    return out;
}
