package com.renyxin.localalbum.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupContractTest {
    @Test
    fun `v3 manifest contract includes important user state`() {
        val tables = BackupContract.tables.map { it.table }.toSet()
        assertTrue("media_items" in tables)
        assertTrue("faces" in tables)
        assertTrue("media_embeddings" in tables)
        assertTrue("feature_store" in tables)
        assertTrue("plugin_manifest" in tables)
        assertTrue("face_cluster_meta" in tables)
        assertTrue("face_cluster_prototypes" in tables)
        assertTrue("semantic_index_meta" in tables)
        assertTrue("deletion_tombstones" in tables)
        assertTrue("custom_albums" in tables)
        assertTrue("custom_album_media" in tables)
        assertTrue("user_tags" in tables)
        assertTrue("media_tag_refs" in tables)
        assertTrue("video_segment_embeddings" in tables)
        assertTrue("face_cluster_tags" in tables)
        assertEquals(
            setOf("embeddingBlob"),
            BackupContract.byEntry.getValue("video_segment_embeddings.ndjson").blobColumns,
        )
        assertTrue(BackupContract.CAP_USER_ORGANIZATION in BackupContract.knownCapabilities)
        assertTrue(
            BackupContract.tables
                .filter { it.capability == BackupContract.CAP_USER_ORGANIZATION }
                .all { !it.required },
        )
        assertEquals(3, BackupContract.VERSION)
    }

    @Test
    fun `regenerable and transient tables are explicitly excluded`() {
        val included = BackupContract.tables.map { it.table }.toSet()
        listOf("thumbnail_cache_entries", "thumbnail_tasks", "thumbnail_lane_wake", "analysis_tasks", "scan_runs",
            "scan_staging", "media_change_events", "media_store_references",
            "semantic_maintenance_runs", "duplicate_groups", "duplicate_members",
            "library_volumes", "sync_device_cursors", "lan_upgrade_checkpoints", "pending_portable_deltas")
            .forEach { table ->
                assertFalse(table in included)
                assertTrue(table in BackupContract.excludedTables)
            }
    }

    @Test
    fun `privacy error never renders raw path or json`() {
        val path = "/storage/emulated/0/Private/secret.jpg"
        val error = BackupError("media.ndjson", 7, pathHash = BackupError.pathHash(path), type = BackupErrorType.FIELD_TYPE, messageCode = "bad_field")
        val message = error.friendlyMessage()
        assertFalse(message.contains(path))
        assertFalse(message.contains("secret.jpg"))
        assertTrue(message.contains("media.ndjson"))
        assertTrue(message.contains("第 7 行"))
    }

    @Test
    fun `every Room v37 schema entity is accounted for in BackupContract without overlap`() {
        val schemaJson = loadSchemaV37Json()
        val entities = schemaJson.getJSONObject("database").getJSONArray("entities")
        val schemaTables = (0 until entities.length())
            .map { entities.getJSONObject(it).getString("tableName") }
            .toSet()

        val included = BackupContract.tables.map { it.table }.toSet()
        val excluded = BackupContract.excludedTables.filterNot { ':' in it }.toSet()

        assertEquals(emptySet<String>(), included intersect excluded)
        assertEquals(emptySet<String>(), schemaTables - included - excluded)
        assertEquals(emptySet<String>(), (included + excluded) - schemaTables)
        assertTrue("album_snapshot_directories" in BackupContract.excludedTables)
        assertTrue("album_snapshot_meta" in BackupContract.excludedTables)
        assertTrue("backup_import_staging" in BackupContract.excludedTables)
    }

    @Test
    fun `all BLOB columns in backed-up tables are declared in BackupContract`() {
        val schemaJson = loadSchemaV37Json()
        val entities = schemaJson.getJSONObject("database").getJSONArray("entities")
        val blobColumnsByTable = buildMap<String, Set<String>> {
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val tableName = entity.getString("tableName")
                val fields = entity.getJSONArray("fields")
                val blobs = buildSet {
                    for (j in 0 until fields.length()) {
                        val field = fields.getJSONObject(j)
                        if (field.optString("affinity") == "BLOB") {
                            add(field.getString("columnName"))
                        }
                    }
                }
                put(tableName, blobs)
            }
        }

        BackupContract.tables.forEach { table ->
            val expectedBlobs = blobColumnsByTable[table.table] ?: emptySet()
            assertEquals("BLOB column mismatch for ${table.table}", expectedBlobs, table.blobColumns)
        }
    }

    private fun loadSchemaV37Json(): org.json.JSONObject {
        val projectRoot = generateSequence(java.io.File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { current ->
            current.parentFile?.takeUnless { it == current }
        }.firstOrNull { java.io.File(it, "app/schemas").isDirectory }
            ?: error("Unable to locate app/schemas from user.dir")
        val schemaFile = java.io.File(projectRoot, "app/schemas/com.renyxin.localalbum.data.db.AppDatabase/37.json")
        return org.json.JSONObject(schemaFile.readText(Charsets.UTF_8))
    }
}
