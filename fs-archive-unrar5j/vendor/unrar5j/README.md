# Vendored unrar5j

Source: [RealBurst/unrar5j](https://github.com/RealBurst/unrar5j), revision
`e8eb8b66dcfe863e3314f0f10e5aec2537f3f30e` (2.1.0). Apache-2.0, see LICENSE.

Twig uses upstream's Swing-free decoder and seekable `RarArchive` streaming API.
Twig adapts `Rar5Crypto.java` to use its shared Bouncy Castle dependency for
PBKDF2 on Android. To update, import the Java sources and license from a pinned
upstream revision, reapply that adaptation if still needed, then run
`:fs-archive-unrar5j:test` and build both release flavors. Only `libre` depends
on this module.
