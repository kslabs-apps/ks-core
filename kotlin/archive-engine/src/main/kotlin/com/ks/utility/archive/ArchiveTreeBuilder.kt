package com.ks.utility.archive

internal object ArchiveTreeBuilder {
    private class MutableNode(
        val name: String,
        val fullPath: String,
        var isDirectory: Boolean,
        var entry: ArchiveEntry? = null,
    ) {
        val children = linkedMapOf<String, MutableNode>()

        fun toImmutable(): ArchiveTreeNode {
            val childNodes = children.values
                .map { it.toImmutable() }
                .sortedWith(compareByDescending<ArchiveTreeNode> { it.isDirectory }.thenBy { it.name.lowercase() })
            val size = if (isDirectory) {
                childNodes.sumOf { it.totalUncompressedSize }
            } else {
                (entry?.uncompressedSize ?: 0L).coerceAtLeast(0L)
            }
            val count = if (isDirectory) {
                childNodes.sumOf { it.fileCount }
            } else {
                1
            }
            return ArchiveTreeNode(
                name = name,
                fullPath = fullPath,
                isDirectory = isDirectory,
                entry = entry,
                children = childNodes,
                totalUncompressedSize = size,
                fileCount = count,
            )
        }
    }

    fun build(entries: List<ArchiveEntry>): ArchiveTreeNode {
        val root = MutableNode(name = "", fullPath = "", isDirectory = true)
        for (entry in entries) {
            val clean = entry.path.replace('\\', '/').trim('/')
            if (clean.isEmpty()) continue
            val parts = clean.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty()) continue
            var current = root
            for (index in parts.indices) {
                val segment = parts[index]
                val isLast = index == parts.lastIndex
                val pathSoFar = parts.subList(0, index + 1).joinToString("/")
                val child = current.children.getOrPut(segment) {
                    MutableNode(
                        name = segment,
                        fullPath = if (isLast && !entry.isDirectory) pathSoFar else "$pathSoFar/",
                        isDirectory = !isLast || entry.isDirectory,
                    )
                }
                if (!isLast) {
                    child.isDirectory = true
                } else {
                    child.entry = entry
                    if (entry.isDirectory) {
                        child.isDirectory = true
                    }
                }
                current = child
            }
        }
        return root.toImmutable()
    }
}
