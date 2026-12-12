package com.twig.app

import com.twig.core.FileSystem
import com.twig.fs.archive.LibreRarFileSystem

internal fun rarFileSystem(): FileSystem? = LibreRarFileSystem()
