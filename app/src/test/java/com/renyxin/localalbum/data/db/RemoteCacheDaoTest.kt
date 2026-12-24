package com.renyxin.localalbum.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.data.db.dao.RemoteCacheAccessUpdate
import com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RemoteCacheDaoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun crud_evictionOrderAndBulkDelete_workAsExpected() = runTest {
        val dao = db.remoteCacheDao()
        val entries = listOf(
            entry("k-prot-old", "lib1", RemoteCacheEntryEntity.WAY_ORIGINALS, RemoteCacheEntryEntity.TIER_PROTECTED, lastAccess = 100L),
            entry("k-prob-new", "lib1", RemoteCacheEntryEntity.WAY_ORIGINALS, RemoteCacheEntryEntity.TIER_PROBATION, lastAccess = 500L),
            entry("k-prob-old", "lib2", RemoteCacheEntryEntity.WAY_ORIGINALS, RemoteCacheEntryEntity.TIER_PROBATION, lastAccess = 200L),
            entry("k-thumb", "lib1", RemoteCacheEntryEntity.WAY_THUMBS, RemoteCacheEntryEntity.TIER_PROBATION, lastAccess = 50L),
        )
        dao.upsertAll(entries)

        val candidates = dao.getEvictionCandidates(RemoteCacheEntryEntity.WAY_ORIGINALS, limit = 10)
        assertEquals(listOf("k-prob-old", "k-prob-new", "k-prot-old"), candidates.map { it.cacheKey })

        dao.updateAccessBatch(
            listOf(
                RemoteCacheAccessUpdate(
                    cacheKey = "k-prob-old",
                    lastAccessAtMs = 999L,
                    hitCount = 2,
                    queueTier = RemoteCacheEntryEntity.TIER_PROTECTED,
                    lastValidatedAtMs = 999L,
                ),
            ),
        )
        val updated = dao.getByKey("k-prob-old")!!
        assertEquals(RemoteCacheEntryEntity.TIER_PROTECTED, updated.queueTier)
        assertEquals(2, updated.hitCount)
        assertEquals(999L, updated.lastAccessAtMs)

        dao.deleteByLibrary("lib1")
        assertEquals(listOf("k-prob-old"), dao.getAllReady().map { it.cacheKey })

        dao.deleteByWay(RemoteCacheEntryEntity.WAY_ORIGINALS)
        assertTrue(dao.getAllReady().isEmpty())
    }

    @Test
    fun migration37To38_createsTableAndIndices() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(tempFolder.newFolder("mig"), "test_v37.db")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(37) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    },
                )
                .build(),
        )
        try {
            val supportDb = helper.writableDatabase
            AppDatabase.MIGRATION_37_38.migrate(supportDb)

            val tables = mutableSetOf<String>()
            supportDb.query("SELECT name FROM sqlite_master WHERE type='table'").use { c ->
                while (c.moveToNext()) tables += c.getString(0)
            }
            assertTrue("remote_cache_entries" in tables)

            val indices = mutableSetOf<String>()
            supportDb.query("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='remote_cache_entries'").use { c ->
                while (c.moveToNext()) indices += c.getString(0)
            }
            assertTrue("index_remote_cache_way_state_tier_access" in indices)
            assertTrue("index_remote_cache_libraryId" in indices)
            assertTrue("index_remote_cache_extPath" in indices)
        } finally {
            helper.close()
        }
    }

    private fun entry(
        key: String,
        libraryId: String,
        way: String,
        tier: Int,
        lastAccess: Long,
    ) = RemoteCacheEntryEntity(
        cacheKey = key,
        extPath = "ext://$libraryId/$key.jpg",
        libraryId = libraryId,
        way = way,
        sizeClass = if (way == RemoteCacheEntryEntity.WAY_THUMBS) "grid" else "original",
        relFilePath = "${key.take(2)}/$key.jpg",
        byteSize = 1024L,
        remoteSize = 1024L,
        remoteModifiedAtMs = 100L,
        queueTier = tier,
        hitCount = 0,
        createdAtMs = 100L,
        lastAccessAtMs = lastAccess,
        lastValidatedAtMs = 100L,
    )
}
