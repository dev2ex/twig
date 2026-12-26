/* config.h — pre-generated for Android NDK (Linux/Bionic) */
#pragma once

#define HAVE_ARPA_INET_H     1
#define HAVE_DLFCN_H         1
#define HAVE_FCNTL_H         1
#define HAVE_INTTYPES_H      1
#define HAVE_NETDB_H         1
#define HAVE_NETINET_IN_H    1
#define HAVE_NETINET_TCP_H   1
#define HAVE_POLL_H          1
#define HAVE_SOCKADDR_STORAGE 1
#define HAVE_ERRNO_H         1
#define HAVE_STRINGS_H       1
#define HAVE_STDINT_H        1
#define HAVE_STDIO_H         1
#define HAVE_STDLIB_H        1
#define HAVE_STRING_H        1
#define HAVE_SYS_ERRNO_H     1
#define HAVE_SYS_FCNTL_H     1
#define HAVE_SYS_IOCTL_H     1
#define HAVE_SYS_POLL_H      1
#define HAVE_SYS_SOCKET_H    1
#define HAVE_SYS_STAT_H      1
#define HAVE_SYS_TYPES_H     1
#define HAVE_SYS_TIME_H      1
#define HAVE_SYS_UIO_H       1
#define HAVE_SYS_UNISTD_H    1
#define HAVE_TIME_H          1
#define HAVE_UNISTD_H        1
#define HAVE_LINGER          1

/* Strong random source for NTLM challenges, salts and nonces. /dev/urandom
 * exists on every supported Android release; getrandom/arc4random_buf are
 * only available from newer platform APIs. */
#define HAVE_DEV_URANDOM     1

#define STDC_HEADERS         1

/* Unused-parameter marker used throughout libsmb2 source */
#define _U_ __attribute__((unused))

/* Android/Linux does NOT have sa_len in struct sockaddr */
/* #undef HAVE_SOCKADDR_LEN */

/* No Kerberos on Android */
/* #undef HAVE_LIBKRB5 */
/* #undef HAVE_GSSAPI_GSSAPI_H */
