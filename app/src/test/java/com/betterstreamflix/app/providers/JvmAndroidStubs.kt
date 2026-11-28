package com.betterstreamflix.app.providers

import com.betterstreamflix.app.utils.UserPreferences
import org.json.JSONObject
import java.lang.reflect.Proxy

/**
 * Shared JVM stubs so provider classes can initialize under local unit tests:
 * UserPreferences.providerCache + an in-memory SharedPreferences behind the
 * private `prefs` field. BetterStreamflixApp.instance cannot be stubbed (it is
 * an Application) — providers that touch it at clinit still fail, by design.
 */
object JvmAndroidStubs {

    @JvmStatic
    fun install() {
        runCatching {
            UserPreferences.providerCache = JSONObject()
            val field = UserPreferences::class.java.getDeclaredField("prefs")
            field.isAccessible = true
            field.set(UserPreferences, fakeSharedPreferences())
        }
    }

    private fun fakeSharedPreferences(): Any {
        val store = HashMap<String, Any?>()
        val editorHandler = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "putString" -> { store[args[0] as String] = args[1]; null }
                "putStringSet" -> { store[args[0] as String] = args[1]; null }
                "putInt" -> { store[args[0] as String] = args[1]; null }
                "putLong" -> { store[args[0] as String] = args[1]; null }
                "putFloat" -> { store[args[0] as String] = args[1]; null }
                "putBoolean" -> { store[args[0] as String] = args[1]; null }
                "remove" -> { store.remove(args[0] as String); null }
                "clear" -> { store.clear(); null }
                "commit" -> true
                "apply" -> null
                else -> null
            }
        }
        val prefsHandler = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "getString" -> store[args[0] as String] as? String ?: args.getOrNull(1) as? String
                "getStringSet" -> @Suppress("UNCHECKED_CAST") (store[args[0] as String] as? Set<String>)
                    ?: args.getOrNull(1) as? Set<String>
                "getInt" -> store[args[0] as String] as? Int ?: args.getOrNull(1) as? Int ?: 0
                "getLong" -> store[args[0] as String] as? Long ?: args.getOrNull(1) as? Long ?: 0L
                "getFloat" -> store[args[0] as String] as? Float ?: args.getOrNull(1) as? Float ?: 0f
                "getBoolean" -> store[args[0] as String] as? Boolean ?: args.getOrNull(1) as? Boolean ?: false
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> HashMap(store)
                "edit" -> Proxy.newProxyInstance(
                    javaClass.classLoader,
                    arrayOf(android.content.SharedPreferences.Editor::class.java),
                    editorHandler,
                )
                "registerOnSharedPreferenceChangeListener" -> null
                "unregisterOnSharedPreferenceChangeListener" -> null
                else -> null
            }
        }
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(android.content.SharedPreferences::class.java),
            prefsHandler,
        )
    }
}
