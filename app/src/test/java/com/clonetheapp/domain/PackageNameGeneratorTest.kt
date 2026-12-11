package com.clonetheapp.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plan Step 1 RED: validator valid/invalid cases, generator collision skips, suffixed base. */
class PackageNameGeneratorTest {

    // --- PackageNameValidator: labels [a-z][a-zA-Z0-9_]*, >= 2 labels ---

    @Test fun `valid two labels`() { assertTrue(PackageNameValidator.isValid("com.foo")) }
    @Test fun `valid with digits and underscores`() {
        assertTrue(PackageNameValidator.isValid("com.foo2"))
        assertTrue(PackageNameValidator.isValid("com.fo_o"))
        assertTrue(PackageNameValidator.isValid("com.f9o_bar"))
    }
    @Test fun `valid long chain`() { assertTrue(PackageNameValidator.isValid("a.b.c1.d_e.f")) }

    @Test fun `invalid single label`() { assertFalse(PackageNameValidator.isValid("foo")) }
    @Test fun `invalid empty`() { assertFalse(PackageNameValidator.isValid("")) }
    @Test fun `invalid uppercase label start`() { assertFalse(PackageNameValidator.isValid("com.Foo")) }
    @Test fun `invalid uppercase first label`() { assertFalse(PackageNameValidator.isValid("Com.foo")) }
    @Test fun `invalid digit or underscore label start`() {
        assertFalse(PackageNameValidator.isValid("com.1foo"))
        assertFalse(PackageNameValidator.isValid("com._foo"))
        assertFalse(PackageNameValidator.isValid("1com.foo"))
    }
    @Test fun `invalid empty label from dots`() {
        assertFalse(PackageNameValidator.isValid("com..foo"))
        assertFalse(PackageNameValidator.isValid("com."))
        assertFalse(PackageNameValidator.isValid(".foo"))
    }
    @Test fun `invalid dash in label`() { assertFalse(PackageNameValidator.isValid("com.foo-bar")) }

    // --- isValidClonePackage: the clone package must stay out of the framework namespace ---

    @Test fun `android namespace clone package is invalid`() {
        assertTrue("plain package validation still accepts it", PackageNameValidator.isValid("android.foo"))
        assertFalse(PackageNameValidator.isValidClonePackage("android.foo"))
    }
    @Test fun `com android clone package stays valid`() { assertTrue(PackageNameValidator.isValidClonePackage("com.android.chrome2")) }
    @Test fun `ordinary clone package stays valid`() { assertTrue(PackageNameValidator.isValidClonePackage("test.pkg2")) }

    // --- PackageNameGenerator.nextFree: appends 2,3,4... skipping installed + original ---

    @Test fun `first free appends 2 when base installed`() {
        assertEquals("com.foo2", PackageNameGenerator.nextFree("com.foo", setOf("com.foo")))
    }
    @Test fun `skips installed collisions`() {
        assertEquals(
            "com.foo3",
            PackageNameGenerator.nextFree("com.foo", setOf("com.foo", "com.foo2")),
        )
        assertEquals(
            "com.foo5",
            PackageNameGenerator.nextFree("com.foo", setOf("com.foo", "com.foo2", "com.foo3", "com.foo4")),
        )
    }
    @Test fun `skips clone name even when original absent`() {
        assertEquals("com.foo3", PackageNameGenerator.nextFree("com.foo", setOf("com.foo2")))
    }
    @Test fun `never returns the base itself`() {
        assertEquals("com.foo2", PackageNameGenerator.nextFree("com.foo", emptySet()))
    }
    @Test fun `base already suffixed appends further`() {
        assertEquals("com.foo22", PackageNameGenerator.nextFree("com.foo2", setOf("com.foo2")))
        assertEquals("com.foo23", PackageNameGenerator.nextFree("com.foo2", setOf("com.foo2", "com.foo22")))
    }
}
