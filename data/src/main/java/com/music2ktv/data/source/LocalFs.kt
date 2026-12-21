package com.music2ktv.data.source

import com.music2ktv.engine.io.RandomAccessSource
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile

/** 本地/U 盘文件系统，以 [root] 为根。 */
class LocalFs(
    private val root: File,
) : SourceFs {
    override val isRemote: Boolean get() = false
    override val supportsParallelRange: Boolean get() = false
    override val needsBlockCache: Boolean get() = false

    override fun list(path: String): List<FsEntry> {
        val dir = resolve(path)
        if (!dir.isDirectory) throw FileNotFoundException("目录不存在或已拔出：${dir.path}")
        val children = dir.listFiles() ?: throw IOException("无法读取目录（缺少存储权限？）：${dir.path}")
        val normalized = FsPaths.normalize(path)
        // 卷根的 Android/ 为各应用私有数据，即使有「所有文件访问」也不可读，扫描时跳过
        return children.filterNot { normalized.isEmpty() && it.isDirectory && it.name == "Android" }.map {
            FsEntry(
                path = FsPaths.child(normalized, it.name),
                name = it.name,
                isDirectory = it.isDirectory,
                size = if (it.isDirectory) 0 else it.length(),
                modifiedMs = it.lastModified(),
            )
        }
    }

    override fun openRandomAccess(
        path: String,
        size: Long,
    ): RandomAccessSource = FileSource(resolve(path))

    override fun close() = Unit

    private fun resolve(path: String): File {
        val normalized = FsPaths.checked(path)
        return if (normalized.isEmpty()) root else File(root, normalized)
    }

    private class FileSource(
        private val file: File,
    ) : RandomAccessSource {
        override val length: Long get() = file.length()

        override fun read(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            FsPaths.checkRead(position, buffer.size, offset, length)
            if (length == 0) return 0
            return RandomAccessFile(file, "r").use {
                if (position >= it.length()) return -1
                it.seek(position)
                it.read(buffer, offset, length)
            }
        }
    }
}
