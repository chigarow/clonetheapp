package com.clonetheapp.core

import org.junit.Test
import org.junit.Assert.assertNotNull

/** CONFIGURATION CHECK: dependency linkage only, not a RED behavior test. */
class DependencySmokeTest {
    @Test fun dependenciesResolve() {
        assertNotNull(Class.forName("com.android.apksig.ApkSigner"))
        assertNotNull(Class.forName("com.android.tools.build.apkzlib.zip.ZFile"))
    }
}
