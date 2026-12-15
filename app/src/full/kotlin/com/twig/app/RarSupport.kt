package com.twig.app

import com.twig.core.FileSystem
import com.twig.fs.archive.RarFileSystem

internal fun rarFileSystem(): FileSystem? = RarFileSystem()
