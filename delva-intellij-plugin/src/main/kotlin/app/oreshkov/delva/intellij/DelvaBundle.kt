package app.oreshkov.delva.intellij

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.NonNls
import org.jetbrains.annotations.PropertyKey

@NonNls
private const val BUNDLE = "messages.DelvaBundle"

/** The plugin's texts, in the language of the IDE's language pack where one translates them. */
internal object DelvaBundle {
    // Delegated to rather than extended, as the platform asks of a bundle class.
    private val instance = DynamicBundle(DelvaBundle::class.java, BUNDLE)

    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): @Nls String =
        instance.getMessage(key, *params)
}
