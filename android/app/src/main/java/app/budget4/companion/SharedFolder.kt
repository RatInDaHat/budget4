package app.budget4.companion

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.IOException

/**
 * The Syncthing folder the phone shares with the desktop, reached through the system file picker
 * (Storage Access Framework), since Android no longer gives apps plain paths to shared storage.
 *
 * Paths are relative to the folder, with `/` between parts, e.g. `inbox/abc123.jsonl`.
 */
class SharedFolder(private val context: Context, private val root: Uri) {

    private fun rootDoc(): DocumentFile = DocumentFile.fromTreeUri(context, root)
        ?: throw IOException("The shared folder isn't available any more. Choose it again in setup.")

    /** The file or folder at [path], or null when it doesn't exist. */
    private fun find(path: String): DocumentFile? {
        var cur: DocumentFile = rootDoc()
        for (part in path.split('/')) {
            cur = cur.findFile(part) ?: return null
        }
        return cur
    }

    fun readText(path: String): String? {
        val file = find(path)?.takeIf { it.isFile } ?: return null
        return context.contentResolver.openInputStream(file.uri)?.use { it.bufferedReader().readText() }
    }

    /** Replaces the whole file. Used for files this phone owns outright (its status file). */
    fun writeText(path: String, text: String) {
        val file = fileAt(path)
        context.contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ?: throw IOException("Couldn't write $path")
    }

    /** Adds one line to the end of a file, creating it if needed. Used for the inbox. */
    fun appendLine(path: String, line: String) {
        require(!line.contains('\n')) { "One line at a time" }
        val file = fileAt(path)
        context.contentResolver.openOutputStream(file.uri, "wa")?.use { it.write((line + "\n").toByteArray(Charsets.UTF_8)) }
            ?: throw IOException("Couldn't write $path")
    }

    /** The file at [path], created with its folders when missing. */
    private fun fileAt(path: String): DocumentFile {
        val parts = path.split('/')
        var dir = rootDoc()
        for (folder in parts.dropLast(1)) {
            dir = dir.findFile(folder)?.takeIf { it.isDirectory }
                ?: dir.createDirectory(folder)
                ?: throw IOException("Couldn't create folder $folder")
        }
        val name = parts.last()
        return dir.findFile(name)
            // Generic type, so the provider keeps the exact file name (.json, .jsonl).
            ?: dir.createFile("application/octet-stream", name)
            ?: throw IOException("Couldn't create $path")
    }
}
