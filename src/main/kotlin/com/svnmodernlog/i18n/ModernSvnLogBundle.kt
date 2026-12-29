package com.svnmodernlog.i18n

import com.intellij.DynamicBundle
import org.jetbrains.annotations.PropertyKey

private const val BUNDLE = "messages.ModernSvnLogBundle"

object ModernSvnLogBundle : DynamicBundle(ModernSvnLogBundle::class.java, BUNDLE) {

    @JvmStatic
    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): String {
        if (params.isEmpty()) return getMessage(key)
        // Convert numeric arguments to plain strings so MessageFormat never inserts locale thousand separators (e.g. r123,456)
        val safeParams = Array<Any>(params.size) { idx ->
            when (val p = params[idx]) {
                is Number -> p.toString()
                else -> p
            }
        }
        return getMessage(key, *safeParams)
    }
}
