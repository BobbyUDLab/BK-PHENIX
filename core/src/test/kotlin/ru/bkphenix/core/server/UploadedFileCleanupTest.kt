package ru.bkphenix.core.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UploadedFileCleanupTest {
    @Test
    fun `удаляются только уже выгруженные файлы`() {
        val delete = UploadedFileCleanup.filesToDelete(
            localNames = listOf("phenix_a.jsonl", "phenix_b.jsonl", "gnss_log_a.txt"),
            uploadedNames = setOf("phenix_a.jsonl", "gnss_log_a.txt"),
            keepNames = setOf("gnss_log_a.txt"),
        )
        assertEquals(listOf("phenix_a.jsonl"), delete)
    }
}
