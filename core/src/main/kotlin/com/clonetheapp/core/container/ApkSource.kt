package com.clonetheapp.core.container

import java.io.File

sealed interface ApkSource {
    data class FileSource(val file: File) : ApkSource
    data class DirectorySource(val dir: File) : ApkSource
    data class InstalledAppSource(val files: List<File>, val packageName: String) : ApkSource
}
