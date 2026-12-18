package de.iptvplayer.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class StringFormatTest {
    private val formatted = Regex("""<string name="([^"]+)"[^>]*>([^<]*)</string>""")
        .findAll(File("src/main/res/values/strings.xml").readText() + File("src/main/res/values-de/strings.xml").readText())
        .filter { Regex("""%(\d\$)?[sdf]""").containsMatchIn(it.groupValues[2]) }
        .map { it.groupValues[1] }
        .toSet()

    @Test
    fun formattedStringsAlwaysGetArguments() {
        val bad = File("src/main/java").walk().filter { it.extension == "kt" }.flatMap { f ->
            Regex("""str\(R\.string\.(\w+)\)""").findAll(f.readText()).map { it.groupValues[1] to f.name }
        }.filter { it.first in formatted }.toList()
        assertTrue("Format strings without arguments: $bad", bad.isEmpty())
    }
}
