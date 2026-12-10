import kotlin.test.Test
import kotlin.test.assertEquals

class CheckPublishedKotlinTest {
    private fun module(vararg dependencies: String) = """
        {
          "formatVersion": "1.1",
          "variants": [
            { "name": "apiElements", "dependencies": [${dependencies.joinToString(",")}] },
            { "name": "sourcesElements" }
          ]
        }
    """

    private fun dependency(group: String, module: String, version: String?) =
        """{ "group": "$group", "module": "$module"${version?.let { """, "version": { "requires": "$it" }""" } ?: ""} }"""

    @Test
    fun acceptsKotlinLibrariesOnTheFloor() {
        val json = module(
            dependency("org.jetbrains.kotlin", "kotlin-stdlib", "2.4.21"),
            dependency("org.jetbrains.kotlin", "kotlin-test", "2.4.21"),
            dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-core", "1.11.0"),
        )
        assertEquals(emptyList(), kotlinOffTheFloor(json, "2.4.21"))
    }

    @Test
    fun findsTheCompilersStandardLibrary() {
        val json = module(dependency("org.jetbrains.kotlin", "kotlin-stdlib", "2.5.0"))
        assertEquals(listOf("apiElements: org.jetbrains.kotlin:kotlin-stdlib:2.5.0"), kotlinOffTheFloor(json, "2.4.21"))
    }

    @Test
    fun findsAKotlinLibraryWithoutAVersion() {
        val json = module(dependency("org.jetbrains.kotlin", "kotlin-test", null))
        assertEquals(listOf("apiElements: org.jetbrains.kotlin:kotlin-test:(no version)"), kotlinOffTheFloor(json, "2.4.21"))
    }
}
