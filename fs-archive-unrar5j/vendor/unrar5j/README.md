# Vendored unrar5j

Source: [dev2ex/unrar5j](https://github.com/dev2ex/unrar5j), fork commit
`361f99a`, based on [RealBurst/unrar5j](https://github.com/RealBurst/unrar5j)
commit `0f9d6ead6a75adf940b90082fb4d2d746d8e9c9c`. Apache-2.0, see LICENSE.

Twig uses the fork's Swing-free decoder and seekable `RarArchive` streaming API.
Twig carries one additional adaptation in `Rar5Crypto.java` to use its shared
Bouncy Castle dependency for PBKDF2. To update, import the source from a pinned
revision, reapply that adaptation if still needed, then run
`:fs-archive-unrar5j:test` and build both release flavors. Only `libre` depends
on this module.
