package studio.fujilink.core

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes

/**
 * Localized text for domain code that runs outside a composable. Android supplies
 * the current application resources; JVM tests install the Chinese resource table.
 */
internal object AppText {
    @Volatile private var resources: Resources? = null
    @Volatile private var resolver: ((Int, Array<out Any>) -> String)? = null

    fun update(context: Context) {
        resources = context.resources
    }

    fun installResolverForTests(resolve: (Int, Array<out Any>) -> String) {
        resolver = resolve
    }

    fun get(@StringRes id: Int, vararg args: Any): String {
        resolver?.let { return it(id, args) }
        val res = checkNotNull(resources) { "Localized resources are not initialized" }
        return if (args.isEmpty()) res.getString(id) else res.getString(id, *args)
    }
}

internal fun tr(@StringRes id: Int, vararg args: Any): String = AppText.get(id, *args)
