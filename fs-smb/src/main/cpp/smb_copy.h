#ifndef TWIG_SMB_COPY_H
#define TWIG_SMB_COPY_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

struct smb2_context;
struct smb2fh;

/* 0 on success, 1 if the server declines, 2 if an IOCTL lost its connection,
 * negative on other failures. The caller must destroy the context on 2. */
int twig_smb_move(struct smb2_context *ctx, const char *from, const char *to);
int twig_smb_resume_key(struct smb2_context *ctx, struct smb2fh *source, uint8_t key[24]);
int twig_smb_copy_range(struct smb2_context *ctx, struct smb2fh *target, const uint8_t key[24],
                        uint64_t offset, uint32_t length);

#ifdef __cplusplus
}
#endif
#endif
