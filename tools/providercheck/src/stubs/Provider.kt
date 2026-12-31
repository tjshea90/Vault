@file:Suppress("unused", "UNUSED_PARAMETER", "MayBeConstant")
package android.provider

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri

abstract class DocumentsProvider {
    val context: Context? = Context()
    abstract fun onCreate(): Boolean
    abstract fun queryRoots(projection: Array<out String>?): Cursor
    abstract fun queryDocument(documentId: String, projection: Array<out String>?): Cursor
    abstract fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor
    abstract fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor
    abstract fun isChildDocument(parentDocumentId: String, documentId: String): Boolean
    abstract fun getDocumentType(documentId: String): String
    abstract fun openDocument(documentId: String, mode: String, signal: android.os.CancellationSignal?): android.os.ParcelFileDescriptor
    abstract fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String
    abstract fun deleteDocument(documentId: String)
    abstract fun renameDocument(documentId: String, displayName: String): String
    abstract fun openDocumentThumbnail(documentId: String, sizeHint: android.graphics.Point?, signal: android.os.CancellationSignal?): android.content.res.AssetFileDescriptor
}

object DocumentsContract {
    @JvmStatic fun buildDocumentUri(a: String, id: String) = Uri("doc", id)
    @JvmStatic fun buildRootsUri(a: String) = Uri("roots", "")
    @JvmStatic fun buildChildDocumentsUri(a: String, id: String) = Uri("kids", id)
    object Document {
        const val COLUMN_DOCUMENT_ID = "document_id"; const val COLUMN_DISPLAY_NAME = "_display_name"; const val COLUMN_MIME_TYPE = "mime_type"
        const val COLUMN_SIZE = "_size"; const val COLUMN_LAST_MODIFIED = "last_modified"; const val COLUMN_FLAGS = "flags"
        const val MIME_TYPE_DIR = "vnd.android.document/directory"
        const val FLAG_SUPPORTS_WRITE = 2; const val FLAG_SUPPORTS_DELETE = 4; const val FLAG_SUPPORTS_RENAME = 64; const val FLAG_SUPPORTS_THUMBNAIL = 1; const val FLAG_DIR_SUPPORTS_CREATE = 8
    }
    object Root {
        const val COLUMN_ROOT_ID = "root_id"; const val COLUMN_FLAGS = "flags"; const val COLUMN_TITLE = "title"; const val COLUMN_SUMMARY = "summary"
        const val COLUMN_DOCUMENT_ID = "document_id"; const val COLUMN_ICON = "icon"; const val COLUMN_AVAILABLE_BYTES = "available_bytes"; const val COLUMN_MIME_TYPES = "mime_types"
        const val FLAG_SUPPORTS_CREATE = 1; const val FLAG_SUPPORTS_SEARCH = 8; const val FLAG_SUPPORTS_IS_CHILD = 16; const val FLAG_LOCAL_ONLY = 2
    }
}
