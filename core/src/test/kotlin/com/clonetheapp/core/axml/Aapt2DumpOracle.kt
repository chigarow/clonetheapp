package com.clonetheapp.core.axml

import java.io.File

object Aapt2DumpOracle {
    fun dump(apk: File, entry: String = "AndroidManifest.xml"): String {
        val home = System.getenv("ANDROID_HOME")
        if (home.isNullOrEmpty()) { println("SKIP aapt2 oracle: ANDROID_HOME absent"); return "" }
        val log = File.createTempFile("aapt2-oracle", ".log")
        try {
            val process = ProcessBuilder("$home/build-tools/36.0.0/aapt2", "dump", "xmltree", apk.absolutePath, "--file", entry)
                .redirectErrorStream(true).redirectOutput(log).start()
            check(process.waitFor() == 0) { log.readText().takeLast(4000) }
            println("PASS aapt2 APK xmltree oracle: $entry")
            return log.readText()
        } finally { log.delete() }
    }
}
