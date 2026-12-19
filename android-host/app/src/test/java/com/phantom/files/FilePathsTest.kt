package com.phantom.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [FilePaths]: pure path validation for the File
 * Manager. No path may escape its granted root.
 */
class FilePathsTest {

    @Test
    fun `empty path is the root`() {
        assertEquals(emptyList<String>(), FilePaths.segments(""))
    }

    @Test
    fun `simple paths split into segments`() {
        assertEquals(listOf("Docs"), FilePaths.segments("Docs"))
        assertEquals(
            listOf("Docs", "2026", "report.pdf"),
            FilePaths.segments("Docs/2026/report.pdf"),
        )
    }

    @Test
    fun `dot-dot segments are rejected`() {
        assertNull(FilePaths.segments(".."))
        assertNull(FilePaths.segments("../"))
        assertNull(FilePaths.segments("Docs/../.."))
        assertNull(FilePaths.segments("Docs/../../etc"))
        assertNull(FilePaths.segments("../Docs"))
    }

    @Test
    fun `dot segments and empty segments are rejected`() {
        assertNull(FilePaths.segments("."))
        assertNull(FilePaths.segments("Docs/./file.txt"))
        assertNull(FilePaths.segments("Docs//file.txt"))
        assertNull(FilePaths.segments("Docs/"))
        assertNull(FilePaths.segments("/Docs"))
    }

    @Test
    fun `absolute paths and backslashes are rejected`() {
        assertNull(FilePaths.segments("/etc/passwd"))
        assertNull(FilePaths.segments("C:\\Windows"))
        assertNull(FilePaths.segments("Docs\\file.txt"))
        assertNull(FilePaths.segments("a\u0000b"))
    }

    @Test
    fun `valid names pass`() {
        assertTrue(FilePaths.isValidName("report.pdf"))
        assertTrue(FilePaths.isValidName("My Folder"))
        assertTrue(FilePaths.isValidName("a"))
        assertTrue(FilePaths.isValidName(".hidden"))
    }

    @Test
    fun `invalid names fail`() {
        assertFalse(FilePaths.isValidName(""))
        assertFalse(FilePaths.isValidName("."))
        assertFalse(FilePaths.isValidName(".."))
        assertFalse(FilePaths.isValidName("a/b"))
        assertFalse(FilePaths.isValidName("a\\b"))
        assertFalse(FilePaths.isValidName("a\u0000b"))
        assertFalse(FilePaths.isValidName("x".repeat(256)))
    }

    @Test
    fun `join and parent helpers behave`() {
        assertEquals("a/b/c", FilePaths.join(listOf("a", "b", "c")))
        assertEquals("", FilePaths.join(emptyList()))
        assertEquals("a/b", FilePaths.parentOf("a/b/c"))
        assertEquals("", FilePaths.parentOf("a"))
        assertNull(FilePaths.parentOf(""))
        assertEquals("c", FilePaths.fileNameOf("a/b/c"))
        assertNull(FilePaths.fileNameOf(""))
    }
}
