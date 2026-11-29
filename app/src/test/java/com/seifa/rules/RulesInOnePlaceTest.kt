package com.seifa.rules

import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * Keeps Seifa's rules in one place ([SeifaRules]).
 *
 * 1. The two classes that decide what happens — the trip logic and the
 *    safety check — may not contain numbers of their own.
 * 2. No other file may declare a named numeric constant, except the
 *    engineering files listed here (sensor rates, filters, notification ids).
 *
 * If this test fails, move the number into SeifaRules.kt and read it from there.
 */
class RulesInOnePlaceTest {

    private val root: File = listOf("src/main/java/com/seifa", "main/java/com/seifa", "app/src/main/java/com/seifa")
        .map(::File).first { it.isDirectory }

    /** Code only: comments and text in quotes don't count. */
    private fun code(file: File): List<Pair<Int, String>> {
        var inBlock = false
        return file.readLines().mapIndexed { i, raw ->
            var line = raw
            if (inBlock) {
                val end = line.indexOf("*/")
                if (end < 0) return@mapIndexed (i + 1) to "" else { line = line.substring(end + 2); inBlock = false }
            }
            line = line.replace(Regex("\"(\\\\.|[^\"\\\\])*\""), "\"\"")
            val start = line.indexOf("/*")
            if (start >= 0) {
                val end = line.indexOf("*/", start + 2)
                if (end < 0) { inBlock = true; line = line.substring(0, start) } else line = line.removeRange(start, end + 2)
            }
            (i + 1) to line.substringBefore("//")
        }
    }

    @Test
    fun `the trip logic and the safety check contain no numbers of their own`() {
        // Harmless housekeeping values: counts of 0/1/2, ms-per-second, km/h factor,
        // and two fixed pacing intervals (position once a second, map refresh every 5 s).
        val allowed = setOf("0", "1", "2", "0.0", "1.0", "2.0", "1000", "1_000", "5_000", "3.6")
        val number = Regex("(?<![A-Za-z_.])\\d[\\d_]*(\\.\\d+)?(?=[fFL]?\\b)")
        val offenders = listOf("journey/JourneyTracker.kt", "safety/SafetyMonitor.kt").flatMap { path ->
            code(File(root, path)).flatMap { (n, line) ->
                number.findAll(line).map { it.value }.filter { it !in allowed }.map { "$path:$n  $it  ->  ${line.trim()}" }.toList()
            }
        }
        assertTrue(offenders.isEmpty(), "Numbers that belong in SeifaRules.kt:\n" + offenders.joinToString("\n"))
    }

    @Test
    fun `named numeric constants live only in SeifaRules or the listed engineering files`() {
        val engineering = setOf(
            "sensor/MotionSensorCollector.kt",      // sampling rates, buffer sizes
            "location/LocationTracker.kt",          // GPS filter
            "journey/GeoMath.kt",                   // Earth radius
            "motion/AccelerometerAnalyzer.kt",      // vibration analysis
            "motion/ActivityRecognitionProvider.kt",// polling interval
            "motion/DriveDetectionEngine.kt",       // fusion weights and tick rate
            "motion/PowerLog.kt",                   // log length
            "service/background/DriveMonitoringWorker.kt", // restart back-off, tick rate
            "safety/ui/CarLocationMap.kt",          // map zoom
            "safety/SafetyCoordinator.kt",          // how often state is saved
            "MainActivity.kt"                       // step size of the testing +/- buttons
        )
        val constant = Regex("const val ([A-Za-z_]+)\\s*(:\\s*\\w+)?\\s*=\\s*-?\\d")
        val offenders = root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            val path = file.relativeTo(root).path.replace('\\', '/')
            if (path.startsWith("rules/") || path in engineering) emptySequence()
            else code(file).asSequence().mapNotNull { (n, line) ->
                val name = constant.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
                if (name.endsWith("_ID") || name.contains("REQUEST")) null else "$path:$n  $name"
            }
        }.toList()
        assertTrue(offenders.isEmpty(), "Constants that belong in SeifaRules.kt:\n" + offenders.joinToString("\n"))
    }
}
