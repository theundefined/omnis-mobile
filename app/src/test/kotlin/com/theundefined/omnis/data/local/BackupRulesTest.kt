package com.theundefined.omnis.data.local

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

/** Plik z hasłami nie może trafić do kopii w chmurze ani na inne urządzenie. */
class BackupRulesTest {

    private fun parse(path: String): Element =
        DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(File("src/main/$path"))
            .documentElement

    private fun Element.excluded(): List<String> {
        val nodes = getElementsByTagName("exclude")
        return (0 until nodes.length)
            .map { nodes.item(it) as Element }
            .map { "${it.getAttribute("domain")}/${it.getAttribute("path")}" }
    }

    @Test
    fun `accounts file is excluded from every kind of backup`() {
        val file = listOf("sharedpref/$ACCOUNTS_PREFS_NAME.xml")
        val app =
            parse("AndroidManifest.xml").getElementsByTagName("application").item(0) as Element
        assertEquals("@xml/data_extraction_rules", app.getAttribute("android:dataExtractionRules"))
        assertEquals("@xml/full_backup_content", app.getAttribute("android:fullBackupContent"))

        val rules = parse("res/xml/data_extraction_rules.xml")
        listOf("cloud-backup", "device-transfer").forEach {
            assertEquals(file, (rules.getElementsByTagName(it).item(0) as Element).excluded())
        }
        assertEquals(file, parse("res/xml/full_backup_content.xml").excluded())
    }
}
