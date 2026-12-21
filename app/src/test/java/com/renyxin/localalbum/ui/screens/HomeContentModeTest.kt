package com.renyxin.localalbum.ui.screens

import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.data.db.entity.LibraryPipelineState
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeContentModeTest {
    @Test
    fun `first launch without request keeps empty library state`() {
        assertEquals(
            HomeContentMode.EMPTY,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.UNINITIALIZED,
                    hasBaseline = false,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.NOT_LOADING,
            ),
        )
    }

    @Test
    fun `configured roots without first scan request do not show building overlay`() {
        assertEquals(
            HomeContentMode.EMPTY,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.INITIAL_SCAN,
                    hasBaseline = false,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.NOT_LOADING,
            ),
        )
    }

    @Test
    fun `requested first scan shows building even before results`() {
        assertEquals(
            HomeContentMode.BUILDING,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.UNINITIALIZED,
                    hasBaseline = false,
                    rebuildRequested = true,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.NOT_LOADING,
            ),
        )
    }

    @Test
    fun `initial thumbnails without baseline shows building instead of empty`() {
        assertEquals(
            HomeContentMode.BUILDING,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.INITIAL_THUMBNAILS,
                    hasBaseline = false,
                    activeRunId = "thumbnail-run",
                ),
                itemCount = 0,
                refresh = HomeRefreshState.NOT_LOADING,
            ),
        )
    }

    @Test
    fun `initial analysis with published items shows grid immediately`() {
        assertEquals(
            HomeContentMode.GRID,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.INITIAL_ANALYSIS,
                    hasBaseline = true,
                ),
                itemCount = 3,
                refresh = HomeRefreshState.LOADING,
            ),
        )
    }

    @Test
    fun `refresh loading without items is not reported as empty`() {
        assertEquals(
            HomeContentMode.LOADING,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.READY,
                    hasBaseline = true,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.LOADING,
            ),
        )
    }

    @Test
    fun `refresh error without items is reported`() {
        assertEquals(
            HomeContentMode.ERROR,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.READY,
                    hasBaseline = true,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.ERROR,
            ),
        )
    }

    @Test
    fun `incremental stages preserve published grid`() {
        listOf(
            LibraryPipelineStage.INCREMENTAL_SCAN,
            LibraryPipelineStage.INCREMENTAL_THUMBNAILS,
            LibraryPipelineStage.INCREMENTAL_PUBLISH,
            LibraryPipelineStage.INCREMENTAL_ANALYSIS,
        ).forEach { stage ->
            assertEquals(
                stage.name,
                HomeContentMode.GRID,
                resolveHomeContentMode(
                    pipelineState = pipeline(stage = stage, hasBaseline = true),
                    itemCount = 5,
                    refresh = HomeRefreshState.LOADING,
                ),
            )
        }
    }

    @Test
    fun `empty is shown only after baseline publication and settled refresh`() {
        assertEquals(
            HomeContentMode.EMPTY,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.READY,
                    hasBaseline = true,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.NOT_LOADING,
            ),
        )
    }

    @Test
    fun `active external sync without items shows syncing state instead of empty`() {
        assertEquals(
            HomeContentMode.SYNCING_EXTERNAL,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.READY,
                    hasBaseline = true,
                ),
                itemCount = 0,
                refresh = HomeRefreshState.NOT_LOADING,
                hasActiveExternalSync = true,
            ),
        )
    }

    @Test
    fun `active external sync with loaded items preserves grid`() {
        assertEquals(
            HomeContentMode.GRID,
            resolveHomeContentMode(
                pipelineState = pipeline(
                    stage = LibraryPipelineStage.READY,
                    hasBaseline = true,
                ),
                itemCount = 12,
                refresh = HomeRefreshState.NOT_LOADING,
                hasActiveExternalSync = true,
            ),
        )
    }

    private fun pipeline(
        stage: LibraryPipelineStage,
        hasBaseline: Boolean,
        activeRunId: String? = null,
        rebuildRequested: Boolean = false,
    ) = LibraryPipelineState(
        stage = stage,
        activeRunId = activeRunId,
        hasPublishedBaseline = hasBaseline,
        publishedGeneration = if (hasBaseline) 7L else 0L,
        rebuildRequested = rebuildRequested,
    )
}
