package androidx.documentfile.provider

import java.io.File

/** A folder or file of this computer as the backup folder's; in this package because the class lets nobody else extend it. */
internal class FileDocument(parent: FileDocument?, val file: File) : DocumentFile(parent) {
    override fun createFile(mimeType: String, displayName: String) = FileDocument(this, File(file, displayName + "." + mimeType.substringAfterLast('/')).apply { createNewFile() })
    override fun createDirectory(displayName: String) = FileDocument(this, File(file, displayName).apply { mkdirs() })
    override fun getUri() = throw UnsupportedOperationException()
    override fun getName() = file.name
    override fun getType(): String? = null
    override fun isDirectory() = file.isDirectory
    override fun isFile() = file.isFile
    override fun isVirtual() = false
    override fun lastModified() = 0L
    override fun length() = file.length()
    override fun canRead() = true
    override fun canWrite() = true
    override fun delete() = file.deleteRecursively()
    override fun exists() = file.exists()
    override fun listFiles() = arrayOf<DocumentFile>()
    override fun renameTo(displayName: String) = false
}
