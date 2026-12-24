package com.renyxin.localalbum.core.storage

import java.io.IOException

/**
 * Thrown when an `ext://` item misses L2 cache and its remote volume is currently offline,
 * allowing grids, Coil fetchers, and Media3 players to show calm offline-uncached UI instead
 * of generic broken-image or I/O failure states.
 */
class RemoteMediaOfflineUncachedException(
    val extPath: String,
    val libraryId: String,
    val sizeClass: String,
    message: String = "External volume '$libraryId' is offline and '$extPath' ($sizeClass) is not cached",
) : IOException(message)
