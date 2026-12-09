package com.clonetheapp.core.container

/**
 * Host selection profile used for bundletool toc.pb variant matching (the .apks
 * device spec: sdkVersion, abi, screen density) and device preflight.
 */
data class DeviceProfile(val abis: List<String>, val sdk: Int, val density: Int)
