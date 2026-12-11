package com.clonetheapp.core.axml

import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode

/**
 * Builds the set-wide [RewritePlan]: scans EVERY member manifest, collects all declared
 * provider authorities (semicolon lists split per entry) and permission/permission-group
 * declarations outside the framework [FRAMEWORK_PERMISSION_PREFIX] namespace, and derives
 * TOTAL deterministic maps identical across member orderings. Declarations under the
 * original package keep today's derivation; every other claimed name becomes
 * `<clonePackage>.<originalName>`. Two different originals deriving the same clone name
 * is a real [ErrorCode.REWRITE_NAME_COLLISION].
 */
class RewritePlanBuilder {
    fun build(
        facts: List<MemberFacts>,
        manifests: List<ByteArray>,
        originalPackage: String,
        clonePackage: String,
        labelLiteral: String?,
        keepOriginalLabel: Boolean,
    ): RewritePlan {
        require(facts.size == manifests.size) {
            "facts (${facts.size}) and manifests (${manifests.size}) must align one to one"
        }
        val authorityMap = LinkedHashMap<String, String>()
        val permissionMap = LinkedHashMap<String, String>()
        val authorityOwner = HashMap<String, String>() // derived clone name -> original authority
        val permissionOwner = HashMap<String, String>()
        fun derive(name: String): String = when {
            name == originalPackage -> clonePackage
            name.startsWith("$originalPackage.") -> clonePackage + name.substring(originalPackage.length)
            else -> "$clonePackage.$name" // arbitrary authorities: unique per clone package
        }
        fun claim(owner: HashMap<String, String>, map: MutableMap<String, String>, original: String, member: String) {
            val derived = derive(original)
            val prior = owner.put(derived, original)
            if (prior != null && prior != original) throw CloneException(
                ErrorCode.REWRITE_NAME_COLLISION, member,
                "'$original' and '$prior' both rewrite to '$derived'")
            map[original] = derived
        }
        for ((member, bytes) in facts.zip(manifests)) {
            val doc = AxmlDocument.parse(bytes)
            val pool = doc.stringPool
            for (e in doc.elements) {
                if (e.namespace != -1) continue
                val tag = pool[e.name]
                for (a in e.attributes) {
                    if (a.namespace == -1 || pool[a.namespace] != ANDROID || a.value.type != 3) continue
                    val name = pool[a.name]
                    val value = pool[a.value.data]
                    when {
                        tag == "provider" && name == "authorities" ->
                            value.split(';').forEach { claim(authorityOwner, authorityMap, it, member.fileName) }
                        tag in DECLARATION_TAGS && name == "name" &&
                            (value == originalPackage || value.startsWith("$originalPackage.")) ->
                            claim(permissionOwner, permissionMap, value, member.fileName)
                        tag in DECLARATION_TAGS && name == "name" &&
                            !value.startsWith(FRAMEWORK_PERMISSION_PREFIX) ->
                            claim(permissionOwner, permissionMap, value, member.fileName)
                    }
                }
            }
        }
        return RewritePlan(originalPackage, clonePackage, authorityMap, permissionMap, labelLiteral, keepOriginalLabel)
    }

    companion object {
        /** Platform-owned permission namespace; declarations here are never renamed. */
        const val FRAMEWORK_PERMISSION_PREFIX = "android."
        private const val ANDROID = "http://schemas.android.com/apk/res/android"
        private val DECLARATION_TAGS = setOf("permission", "permission-group")
    }
}
