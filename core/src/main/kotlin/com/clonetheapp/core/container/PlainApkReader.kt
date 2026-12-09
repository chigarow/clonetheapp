package com.clonetheapp.core.container

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** A plain APK: the archive itself carries AndroidManifest.xml at its root. */
class PlainApkReader(private val inspector: MemberInspector = MemberInspector()) {
    fun read(apk: File): MemberFacts {
        try {
            ZipFile(apk).use { zip ->
                if (zip.getEntry("AndroidManifest.xml") == null) {
                    throw CloneException(
                        ErrorCode.INVALID_APK,
                        member = apk.name,
                        detail = "no AndroidManifest.xml",
                    )
                }
            }
        } catch (e: CloneException) {
            throw e
        } catch (e: IOException) {
            throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = apk.name, detail = e.message)
        }
        return inspector.inspect(apk)
    }
}
