#ifndef TWIG_SMB_COPY_H
#define TWIG_SMB_COPY_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

struct smb2_context;
struct smb2fh;

#define TWIG_SMB_CHUNK_SIZE (1024u * 1024u)
#define TWIG_SMB_MAX_CHUNKS 16u
#define TWIG_SMB_MAX_COPY_BYTES (TWIG_SMB_CHUNK_SIZE * TWIG_SMB_MAX_CHUNKS)

/* Negative values indicate other failures. Destroy the context on CONNECTION_LOST. */
enum twig_smb_result {
    TWIG_SMB_SUCCESS = 0,
    TWIG_SMB_DECLINED = 1,
    TWIG_SMB_CONNECTION_LOST = 2,
};
int twig_smb_move(struct smb2_context *ctx, const char *from, const char *to);
int twig_smb_resume_key(struct smb2_context *ctx, struct smb2fh *source, uint8_t key[24]);
int twig_smb_copy_range(struct smb2_context *ctx, struct smb2fh *target, const uint8_t key[24],
                        uint64_t offset, uint32_t length);

#ifdef __cplusplus
}
#endif
#endif
