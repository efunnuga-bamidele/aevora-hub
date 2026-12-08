package org.aevora.agent.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.ByteArrayOutputStream
import org.aevora.agent.link.AgentStore
import org.aevora.agent.link.ShareEntry
import org.aevora.agent.link.ShareFolder

/**
 * The Aevora Share folder through the Storage Access Framework: the tree the owner picked with
 * ACTION_OPEN_DOCUMENT_TREE, held by a persisted URI permission. No broad storage permission is
 * used. Paths are walked name by name from the tree's root, so nothing outside the tree is
 * reachable. Every failure reads as "nothing there" or false; nothing is thrown to the link.
 */
class SafShareFolder(private val context: Context, private val store: AgentStore) : ShareFolder {
    private val resolver get() = context.contentResolver

    private class Doc(val id: String, val entry: ShareEntry)

    /** Takes a persisted read and write grant on [tree] and makes it the share folder. */
    fun choose(tree: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        resolver.takePersistableUriPermission(tree, flags)
        val old = store.shareTree?.let(Uri::parse)
        store.shareTree = tree.toString()
        if (old != null && old != tree) guard(Unit) { resolver.releasePersistableUriPermission(old, flags) }
    }

    /** The chosen folder's display name, or null when none is chosen. */
    fun label(): String? {
        val tree = tree() ?: return null
        return guard(null) { name(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))) }
    }

    private fun tree(): Uri? {
        val uri = store.shareTree?.let(Uri::parse) ?: return null
        val held = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
        return if (held) uri else null
    }

    override fun chosen() = tree() != null

    override fun stat(path: List<String>): ShareEntry? {
        val tree = tree() ?: return null
        return guard(null) { resolve(tree, path)?.entry }
    }

    override fun list(path: List<String>): List<ShareEntry> {
        val tree = tree() ?: return emptyList()
        return guard(emptyList()) {
            val doc = resolve(tree, path)?.takeIf { it.entry.folder } ?: return@guard emptyList()
            children(tree, doc.id).map { it.entry }
        }
    }

    override fun read(path: List<String>, maxBytes: Int): ByteArray? {
        val tree = tree() ?: return null
        return guard(null) {
            val doc = resolve(tree, path)?.takeIf { !it.entry.folder } ?: return@guard null
            resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, doc.id))?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (out.size() <= maxBytes) {
                    val n = input.read(buf, 0, minOf(buf.size, maxBytes + 1 - out.size()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }
    }

    override fun write(path: List<String>, bytes: ByteArray, replace: Boolean): Boolean {
        val tree = tree() ?: return false
        return guard(false) {
            var parent = root(tree)
            for (name in path.dropLast(1)) {
                val next = children(tree, parent.id).firstOrNull { it.entry.name == name }
                parent = when {
                    next == null -> create(tree, parent.id, Document.MIME_TYPE_DIR, name) ?: return@guard false
                    next.entry.folder -> next
                    else -> return@guard false
                }
            }
            val name = path.last()
            val existing = children(tree, parent.id).firstOrNull { it.entry.name == name }
            val target = when {
                existing == null -> create(tree, parent.id, BINARY, name) ?: return@guard false
                existing.entry.folder || !replace -> return@guard false
                else -> existing
            }
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, target.id)
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: return@guard false
            true
        }
    }

    override fun delete(path: List<String>): Boolean {
        val tree = tree() ?: return false
        return guard(false) {
            val doc = resolve(tree, path)?.takeIf { !it.entry.folder } ?: return@guard false
            DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, doc.id))
        }
    }

    private fun root(tree: Uri) = Doc(DocumentsContract.getTreeDocumentId(tree), ShareEntry("", true, 0, 0))

    private fun resolve(tree: Uri, path: List<String>): Doc? {
        var doc = root(tree)
        for (name in path) {
            if (!doc.entry.folder) return null
            doc = children(tree, doc.id).firstOrNull { it.entry.name == name } ?: return null
        }
        return doc
    }

    private fun children(tree: Uri, parentId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return resolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val entry = ShareEntry(
                        c.getString(1).orEmpty(), c.getString(2) == Document.MIME_TYPE_DIR,
                        if (c.isNull(3)) 0 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4) / 1000,
                    )
                    add(Doc(c.getString(0), entry))
                }
            }
        } ?: emptyList()
    }

    /**
     * Creates [name] under [parentId]. A provider may change the name (a clash, characters it does
     * not allow); then the new document is removed again and null returned, so nothing lands under
     * a name the card did not show.
     */
    private fun create(tree: Uri, parentId: String, mime: String, name: String): Doc? {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        val made = DocumentsContract.createDocument(resolver, parent, mime, name) ?: return null
        if (name(made) != name) {
            DocumentsContract.deleteDocument(resolver, made)
            return null
        }
        return Doc(DocumentsContract.getDocumentId(made), ShareEntry(name, mime == Document.MIME_TYPE_DIR, 0, 0))
    }

    private fun name(doc: Uri): String? =
        resolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }

    private inline fun <T> guard(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: Exception) { // SecurityException, FileNotFoundException, IllegalArgumentException from providers
        fallback
    }

    private companion object {
        const val BINARY = "application/octet-stream"
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
    }
}
