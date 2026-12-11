package com.clonetheapp.core.axml

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode

object ManifestPatcher {
    private const val ANDROID = "http://schemas.android.com/apk/res/android"
    private const val MAIN = "android.intent.action.MAIN"
    private const val LAUNCHER = "android.intent.category.LAUNCHER"
    private val classes = mapOf(
        "application" to setOf("name", "backupAgent", "manageSpaceActivity", "appComponentFactory", "zygotePreloadName"),
        "activity" to setOf("name", "parentActivityName"),
        "activity-alias" to setOf("name", "targetActivity", "parentActivityName"),
        "service" to setOf("name"), "receiver" to setOf("name"), "provider" to setOf("name"),
        "instrumentation" to setOf("name"),
    )
    private val permissionOwners = setOf("application", "activity", "activity-alias", "service", "receiver", "provider", "path-permission")

    fun patch(manifestBytes: ByteArray, plan: RewritePlan, member: String): ByteArray {
        val doc = AxmlDocument.parse(manifestBytes)
        val pool = doc.stringPool
        val root = doc.elements.first()
        fun fail(code: ErrorCode, detail: String): Nothing = throw CloneException(code, member = member, detail = detail)
        // Style offsets belong to individual strings, not the entire pool.
        val encodedPool = pool.encode()
        fun styled(index: Int): Boolean = index >= 0 && index < encodedPool.i32(12) &&
            encodedPool.i32(encodedPool.u16(2) + encodedPool.i32(8) * 4 + index * 4) != -1
        fun describe(a: AxmlAttribute): String {
            val text = when {
                a.rawValue != -1 -> pool[a.rawValue]
                a.value.type == 3 -> pool[a.value.data]
                else -> "<no literal>"
            }
            return "'$text' (type=${a.value.type}, data=0x${a.value.data.toUInt().toString(16)})"
        }
        fun literal(e: StartElement, a: AxmlAttribute, component: Boolean = false): String {
            if (a.value.type != 3 || styled(a.value.data) || styled(a.rawValue)) {
                fail(if (component) ErrorCode.UNSUPPORTED_REQUIRED_MANIFEST_REWRITE else ErrorCode.UNRESOLVABLE_MANIFEST_VALUE,
                    "Cannot rewrite ${pool[e.name]}/${pool[a.name]} value ${describe(a)} as a literal")
            }
            return pool[a.value.data]
        }
        fun android(a: AxmlAttribute) = a.namespace != -1 && pool[a.namespace] == ANDROID
        // Launcher-entry label override looks only at literal names: a resource reference is
        // not a launcher marker, and it is never an error here (the entry just stays untouched).
        fun nameOf(e: StartElement): String? {
            val a = e.attributes.firstOrNull { android(it) && pool[it.name] == "name" } ?: return null
            return if (a.value.type == 3 && !styled(a.value.data) && !styled(a.rawValue)) pool[a.value.data] else null
        }
        fun launcherEntry(e: StartElement) = e.childNodes.any { f ->
            f.namespace == -1 && pool[f.name] == "intent-filter" &&
                f.childNodes.any { it.namespace == -1 && pool[it.name] == "action" && nameOf(it) == MAIN } &&
                f.childNodes.any { it.namespace == -1 && pool[it.name] == "category" && nameOf(it) == LAUNCHER }
        }
        val base = root.attributes.none { it.namespace == -1 && pool[it.name] == "split" }
        root.attributes.firstOrNull { android(it) && pool[it.name] == "sharedUserId" }?.let {
            fail(ErrorCode.SHARED_USER_ID_UNSUPPORTED, "manifest/sharedUserId value ${describe(it)} is unsupported")
        }
        if (doc.elements.any { it.namespace == -1 && pool[it.name] == "permission-tree" })
            fail(ErrorCode.PERMISSION_TREE_UNSUPPORTED, "permission-tree is present")
        for (e in doc.elements) {
            if (e.namespace != -1) continue
            val tag = pool[e.name]
            for (a in e.attributes) {
                val name = pool[a.name]
                if (e === root && a.namespace == -1 && name == "package") {
                    literal(e, a); doc.setString(a, plan.clonePackage); continue
                }
                if (!android(a)) continue
                when {
                    name in classes[tag].orEmpty() -> {
                        val value = literal(e, a, component = true)
                        val expanded = when { value.startsWith(".") -> plan.originalPackage + value
                            '.' !in value -> "${plan.originalPackage}.$value"
                            else -> value }
                        if (expanded != value) doc.setString(a, expanded)
                    }
                    tag == "provider" && name == "authorities" -> {
                        val value = literal(e, a)
                        val mapped = value.split(';').joinToString(";") { authority ->
                            plan.authorityMap[authority] ?: fail(ErrorCode.REWRITE_NAME_COLLISION, "Missing provider/authorities mapping for '$authority' in '$value'")
                        }
                        if (mapped != value) doc.setString(a, mapped)
                    }
                    (tag == "application" || tag == "activity" || tag == "activity-alias") && name == "taskAffinity" -> {
                        val value = literal(e, a)
                        if (value == plan.originalPackage || value.startsWith("${plan.originalPackage}:") || value.startsWith("${plan.originalPackage}."))
                            doc.setString(a, plan.clonePackage + value.removePrefix(plan.originalPackage))
                    }
                    tag == "instrumentation" && name == "targetPackage" -> {
                        if (literal(e, a) == plan.originalPackage) doc.setString(a, plan.clonePackage)
                    }
                    (tag in setOf("permission", "permission-group", "uses-permission", "uses-permission-sdk-23") && name == "name") ||
                        (tag == "permission" && name == "permissionGroup") ||
                        (tag in permissionOwners && name == "permission") ||
                        (tag in setOf("provider", "path-permission") && name in setOf("readPermission", "writePermission")) -> {
                        val value = literal(e, a)
                        val mapped = plan.permissionMap[value]
                        if (mapped == null && tag in setOf("permission", "permission-group") && name == "name" &&
                            (value == plan.originalPackage || value.startsWith("${plan.originalPackage}.")))
                            fail(ErrorCode.REWRITE_NAME_COLLISION, "Missing $tag/name permission mapping for '$value'")
                        if (mapped != null && mapped != value) doc.setString(a, mapped)
                    }
                }
            }
            val labelTarget = (base && !plan.keepOriginalLabel && plan.labelLiteral != null) &&
                (tag == "application" || (tag in setOf("activity", "activity-alias") && launcherEntry(e)))
            if (labelTarget) {
                val label = e.attributes.firstOrNull { android(it) && pool[it.name] == "label" }
                if (label != null) doc.setString(label, plan.labelLiteral)
                else if (tag == "application") doc.addAttribute(e, AxmlAttribute(pool.intern(ANDROID), doc.ensureResourceId("label", 0x01010001),
                    value = TypedValue(3, pool.intern(plan.labelLiteral))))
            }
        }
        return doc.encode()
    }
}
