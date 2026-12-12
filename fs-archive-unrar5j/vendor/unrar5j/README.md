# Vendored unrar5j

Source: [dev2ex/unrar5j](https://github.com/dev2ex/unrar5j), upstream base
`0f9d6ead6a75adf940b90082fb4d2d746d8e9c9c` from
[RealBurst/unrar5j](https://github.com/RealBurst/unrar5j). Apache-2.0, see LICENSE.

Twig carries the Swing removal from fork commit `873036b`, seekable header readers with
bounded RAR5 header decryption, and PBKDF2 through its shared Bouncy Castle
dependency. To update, import the source from a pinned revision, reapply any
local changes still needed, then run `:fs-archive-unrar5j:test` and build both
release flavors. The upstream desktop extraction entry points are unused by
Twig. Only `libre` depends on this module.
