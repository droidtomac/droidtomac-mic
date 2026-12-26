package com.droidtomac.mic

import com.droidtomac.mic.prefs.AppLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationStringsParityTest {

    private val resDir: File by lazy {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate Android res directory from working dir: ${File(".").absolutePath}")
    }

    private fun parseStringsXml(file: File): LinkedHashMap<String, String> {
        assertTrue("Missing strings resource file: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as Element
            val key = elem.getAttribute("name").trim()
            assertFalse("Blank string key in ${file.path}", key.isEmpty())
            assertFalse("Duplicate string key '$key' in ${file.path}", map.containsKey(key))
            val value = elem.textContent
            assertFalse("Empty string value for '$key' in ${file.path}", value.isBlank())
            map[key] = value
        }
        return map
    }

    private fun extractFormatPlaceholders(text: String): List<String> =
        Regex("""%\d+\$[.\d]*[a-zA-Z]""").findAll(text).map { it.value }.sorted().toList()

    @Test
    fun englishAndKoreanStringsHaveIdenticalKeysAndMatchingPlaceholders() {
        val enStrings = parseStringsXml(File(resDir, "values/strings.xml"))
        val koStrings = parseStringsXml(File(resDir, "values-ko/strings.xml"))

        assertTrue("Expected non-empty English strings.xml", enStrings.isNotEmpty())

        val missingInKo = enStrings.keys - koStrings.keys
        val extraInKo = koStrings.keys - enStrings.keys
        assertTrue(
            "Keys present in values/strings.xml but missing in values-ko/strings.xml: $missingInKo",
            missingInKo.isEmpty(),
        )
        assertTrue(
            "Extra keys present in values-ko/strings.xml but missing in values/strings.xml: $extraInKo",
            extraInKo.isEmpty(),
        )
        assertEquals(enStrings.keys, koStrings.keys)

        for ((key, enValue) in enStrings) {
            val koValue = koStrings.getValue(key)
            assertEquals(
                "Format placeholders mismatch for key '$key'",
                extractFormatPlaceholders(enValue),
                extractFormatPlaceholders(koValue),
            )
        }
    }

    @Test
    fun allStringResourcesAreReferencedInMainSources() {
        val enStrings = parseStringsXml(File(resDir, "values/strings.xml"))
        val mainDir = resDir.parentFile ?: error("Missing main directory for ${resDir.path}")
        val sourceCorpus = mainDir
            .walkTopDown()
            .filter { file ->
                file.isFile &&
                    (file.extension == "kt" || file.extension == "xml") &&
                    file.name != "strings.xml"
            }
            .joinToString("\n") { it.readText() }

        val unusedKeys = enStrings.keys.filter { key ->
            !sourceCorpus.contains("R.string.$key") && !sourceCorpus.contains("@string/$key")
        }
        assertTrue(
            "Unused string keys found in values/strings.xml: $unusedKeys",
            unusedKeys.isEmpty(),
        )
    }

    @Test
    fun localesConfigDeclaresEnglishAndKorean() {
        val localesFile = File(resDir, "xml/locales_config.xml")
        assertTrue("Missing locales_config.xml at ${localesFile.path}", localesFile.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(localesFile)
        val nodes = doc.getElementsByTagName("locale")
        val locales = mutableSetOf<String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as Element
            val name = elem.getAttribute("android:name").trim()
            if (name.isNotEmpty()) locales.add(name)
        }
        assertEquals(setOf("en", "ko"), locales)
    }

    @Test
    fun appLanguageTagParsingHandlesSystemKoreanAndEnglish() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag("system"))
        assertEquals(AppLanguage.KOREAN, AppLanguage.fromLanguageTag("ko"))
        assertEquals(AppLanguage.KOREAN, AppLanguage.fromLanguageTag("ko-KR"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en-US"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag("fr"))
    }
}
