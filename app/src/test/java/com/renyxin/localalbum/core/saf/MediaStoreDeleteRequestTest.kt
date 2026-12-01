package com.renyxin.localalbum.core.saf

import android.app.Application
import android.content.ContentResolver
import android.content.ContentUris
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MediaStoreDeleteRequestTest {

    @Test
    fun `chunkPathsForQuery deduplicates and chunks 500 paths into 200 200 100`() {
        val raw = (1..500).map { "/storage/emulated/0/DCIM/img_$it.jpg" } +
            listOf("/storage/emulated/0/DCIM/img_1.jpg", "/storage/emulated/0/DCIM/img_250.jpg")

        val chunks = MediaStoreDeleteRequest.chunkPathsForQuery(raw)

        assertEquals(listOf(200, 200, 100), chunks.map { it.size })
        assertEquals(500, chunks.flatten().toSet().size)
    }

    @Test
    fun `collectionKindForMediaType accepts image video audio and skips MEDIA_TYPE_NONE`() {
        assertEquals(
            MediaStoreDeleteRequest.DeletableMediaCollection.IMAGE,
            MediaStoreDeleteRequest.collectionKindForMediaType(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE),
        )
        assertEquals(
            MediaStoreDeleteRequest.DeletableMediaCollection.VIDEO,
            MediaStoreDeleteRequest.collectionKindForMediaType(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO),
        )
        assertEquals(
            MediaStoreDeleteRequest.DeletableMediaCollection.AUDIO,
            MediaStoreDeleteRequest.collectionKindForMediaType(MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO),
        )
        assertNull(MediaStoreDeleteRequest.collectionKindForMediaType(MediaStore.Files.FileColumns.MEDIA_TYPE_NONE))
        assertNull(MediaStoreDeleteRequest.collectionKindForMediaType(999))
    }

    @Test
    fun `resolveUrisChunked falls back to per-path query when chunk query returns null cursor`() {
        val path = "/storage/emulated/0/DCIM/photo.jpg"
        val resolver = mock(ContentResolver::class.java)
        `when`(
            resolver.query(
                any(Uri::class.java) ?: Uri.EMPTY,
                any(),
                any(Bundle::class.java),
                any(),
            ),
        ).thenAnswer { invocation ->
            val args = invocation.getArgument<Bundle>(2)
            val selection = args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION).orEmpty()
            if (selection.contains(" IN (")) {
                null // Simulate OEM MediaProvider returning null cursor for IN (...)
            } else {
                MatrixCursor(
                    arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DATA,
                        MediaStore.Files.FileColumns.MEDIA_TYPE,
                    ),
                ).apply {
                    addRow(arrayOf(88L, path, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE))
                }
            }
        }

        val resolved = MediaStoreDeleteRequest.resolveUrisChunked(resolver, listOf(path))
        assertEquals(
            ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), 88L),
            resolved[path],
        )
    }
}
