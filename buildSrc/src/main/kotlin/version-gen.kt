// Script para actualizar kei.versions.json con la nueva extensión HentaiYT
# Esto se ejecuta desde dentro del buildSrc del proyecto Anipop

import java.nio.file.Files
import java.util.ArrayList
import java.util.List

fun readKeiVersions(): List<Map.Entry<String, String>> {
    val path = File(rootDir, "src/main/resources/kei.versions.json")
    if (!path.exists()) return emptyList()
    return path.readLines().lines()
        .mapNotNull { it.trim().takeWhile { !it.isWhitespace() } }
        .splitByCharacter('}')
        .filterNot { it.isEmpty() || it.trim().isEmpty() }
        .map { it.split("\n").joinToString("\n") { it.replace("\"\"", "\"").replace("", "") } }
        .mapNotNull { it -> 
            try {
                val list = org.json.JSONArray(it)
                val result = mutableListOf<Map.Entry<String, String>>()
                for (i in 0 until list.length()) {
                    val obj = list.getJSONObject(i)
                    val ext = obj.getString("ext")
                    val version = obj.getString("version")
                    result.add(Map.Entry.of(ext, version))
                }
                result
            } catch (e: Exception) {
                null
            }
        }
}

fun writeKeiVersions(entries: List<Map.Entry<String, String>>?) {
    val path = File(rootDir, "src/main/resources/kei.versions.json")
    entries?.forEach { entry ->
        if (entry.value != "null" && entry.key.isNotEmpty()) {
            file("buildSrc/src/main/kotlin/version-gen.kt", 
                "import org.json.JSONArray\n\nclass VersionGenerator {\n\tfun getVersions(): List<Map.Entry<String, String>> = ${entries.map { "\"${it.key}\" to \"${it.value}\"\"".joinToString(";") }.joinToString("\n\t") }\n\tprivate fun Map.Entry<String, String>.toString() = "${key} : $value"
            }
        )
    }
}

fun main(args: Array<String>) {
    val versions = readKeiVersions()
    val entries = versions.filter { it.value != "null" && it.key.isNotEmpty() }
    
    println("Extensiones actuales:")
    entries.forEach { e -> println("${e.key}:${e.value}") }
    
    // Añadir HentaiYT si no existe
    if (!entries.any { it.key == "HentaiYTExt" }) {
        entries = entries + listOf("HentaiYTExt" to "1")
    }
    
    val sortedEntries = entries.sortedBy { it.key }
    writeKeiVersions(sortedEntries)
    println("\nExtensiones actualizadas:")
    sortedEntries.forEach { e -> println("${e.key}:${e.value}") }
}
