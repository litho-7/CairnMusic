package com.litho.cairn.plugin

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OkHttpStreamDataSourceTest {

    @Test
    fun buildRangeHeaderHandlesFullOpenSuffixAndBoundedRanges() {
        assertNull(OkHttpStreamDataSource.buildRangeHeader(0L, C.LENGTH_UNSET.toLong()))
        assertEquals("bytes=1024-", OkHttpStreamDataSource.buildRangeHeader(1024L, C.LENGTH_UNSET.toLong()))
        assertEquals("bytes=0-63", OkHttpStreamDataSource.buildRangeHeader(0L, 64L))
        assertEquals("bytes=4096-8191", OkHttpStreamDataSource.buildRangeHeader(4096L, 4096L))
    }
}
