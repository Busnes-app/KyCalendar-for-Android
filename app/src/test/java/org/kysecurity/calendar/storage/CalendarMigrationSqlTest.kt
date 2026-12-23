package org.kysecurity.calendar.storage

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The hand-written migration ends at the schema Room generated from the entities. Room checks the
 * same on a device and refuses to open a store that differs; this finds it on any machine.
 */
class CalendarMigrationSqlTest {
    private fun tables(version: Int): Map<String, String> {
        val file = File("schemas/org.kysecurity.calendar.storage.CalendarDatabase/$version.json")
        val entities = JSONObject(file.readText()).getJSONObject("database").getJSONArray("entities")
        return (0 until entities.length()).map(entities::getJSONObject)
            .associate { it.getString("tableName") to it.getString("createSql").replace("\${TABLE_NAME}", it.getString("tableName")) }
    }

    @Test
    fun v1ToV2EndsAtTheGeneratedSchema() {
        val before = tables(1)
        val after = tables(2)
        val created = MIGRATION_1_2_SQL.filter { it.startsWith("CREATE") }
        assertEquals((after - before.keys).values.toSet(), created.toSet())
        val added = MIGRATION_1_2_SQL.mapNotNull { Regex("ALTER TABLE `(\\w+)` ADD COLUMN (.*)").matchEntire(it)?.destructured }
        for ((table, sql) in before) {
            val columns = added.filter { it.component1() == table }.joinToString("") { it.component2() + ", " }
            assertEquals(after.getValue(table), sql.replace("PRIMARY KEY", columns + "PRIMARY KEY"), table)
        }
    }

    @Test
    fun v1ToV2DropsNoRowOrQueuedWrite() {
        assertTrue(MIGRATION_1_2_SQL.none { "DROP" in it })
        assertEquals(listOf("DELETE FROM `sync_state`"), MIGRATION_1_2_SQL.filter { "DELETE" in it })
    }
}
