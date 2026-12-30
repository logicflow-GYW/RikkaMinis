package com.rikkaminis.app.backup

import java.io.File
import java.io.IOException

/** An extraction error must reach the restore report with the relative file name. */
internal fun writeSkillArchiveFile(root: File, relativePath: String, data: ByteArray) {
    val destination = File(root, relativePath)
    val prefix = root.canonicalPath + File.separator
    if (!destination.canonicalPath.startsWith(prefix)) throw IOException("unsafe path $relativePath")
    val parent = destination.parentFile ?: throw IOException("missing parent for $relativePath")
    if (!parent.isDirectory && !parent.mkdirs()) throw IOException("cannot create parent of $relativePath")
    destination.writeBytes(data)
}
