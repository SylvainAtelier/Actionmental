package com.actionmental.data

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** fsync plus same-directory atomic replacement: a crash leaves the old file or the new one, never half of one. */
internal fun File.writeAtomically(text: String) {
    val directory = absoluteFile.parentFile!!
    check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
    val temporary = File.createTempFile(nameWithoutExtension + "-", ".tmp", directory)
    try {
        FileOutputStream(temporary).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        Files.move(temporary.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
