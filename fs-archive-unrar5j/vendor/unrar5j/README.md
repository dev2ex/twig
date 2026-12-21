# Vendored unrar5j

Source: [RealBurst/unrar5j](https://github.com/RealBurst/unrar5j), revision
`b989bc84b74ce86ccdb828f39f059aa4f58aa823` (v3.0.0). See LICENSE and NOTICE.

Twig uses upstream's Swing-free decoder and seekable `RarArchive` streaming API.
Twig adapts `Rar5Crypto.java` to use its shared Bouncy Castle dependency for
PBKDF2 on Android. To update, import the Java sources, license, and notices from a pinned
upstream revision, reapply that adaptation if still needed, then run
`:fs-archive-unrar5j:test` and build both release flavors. Only `libre` depends
on this module.
