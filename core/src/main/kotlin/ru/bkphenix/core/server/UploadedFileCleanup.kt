package ru.bkphenix.core.server

/**
 * Какие локальные файлы можно удалить после успешной выгрузки.
 * Удаляются только имена, которые уже есть в множестве выгруженных; текущая запись не трогается.
 */
public object UploadedFileCleanup {
    public fun filesToDelete(
        localNames: Collection<String>,
        uploadedNames: Set<String>,
        keepNames: Set<String> = emptySet(),
    ): List<String> = localNames.filter { it in uploadedNames && it !in keepNames }
}
