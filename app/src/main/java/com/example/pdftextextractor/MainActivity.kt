package com.example.pdftextextractor

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.example.pdftextextractor.pdf.PdfProcessor
import kotlinx.coroutines.launch
import java.io.IOException

class MainActivity : AppCompatActivity() {
    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }
    private var pickedUri: Uri? = null

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pickedUri = uri
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: SecurityException) {}
            Snackbar.make(findViewById(android.R.id.content), "PDF selected", Snackbar.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSelectPdf).setOnClickListener {
            pickPdf.launch(arrayOf("application/pdf"))
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnProcess).setOnClickListener {
            val uri = pickedUri
            if (uri == null) {
                Snackbar.make(findViewById(android.R.id.content), "Please select a PDF first", Snackbar.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val keywords = findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.inputKeywords).text?.toString()?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
            val after = findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.inputAfter).text?.toString()?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

            lifecycleScope.launch {
                val progress = findViewById<android.widget.ProgressBar>(R.id.progressBar)
                val btnSelect = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSelectPdf)
                val btnProcess = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnProcess)
                try {
                    progress.visibility = android.view.View.VISIBLE
                    btnSelect.isEnabled = false
                    btnProcess.isEnabled = false
                    val processor = PdfProcessor(this@MainActivity)
                    val result = processor.process(contentResolver, uri, PdfProcessor.ProcessConfig(keywords, after))
                    // Preview first page for simplicity
                    val imageView = android.widget.ImageView(this@MainActivity)
                    imageView.setImageBitmap(result.previewBitmaps.firstOrNull())
                    findViewById<android.widget.FrameLayout>(R.id.previewContainer).removeAllViews()
                    findViewById<android.widget.FrameLayout>(R.id.previewContainer).addView(imageView)

                    promptSaveOrDiscard(uri, result.savedBytes)
                } catch (t: Throwable) {
                    t.printStackTrace()
                    Snackbar.make(findViewById(android.R.id.content), "Failed: ${t.message}", Snackbar.LENGTH_LONG).show()
                } finally {
                    progress.visibility = android.view.View.GONE
                    btnSelect.isEnabled = true
                    btnProcess.isEnabled = true
                }
            }
        }
    }

    private fun promptSaveOrDiscard(uri: Uri, bytes: ByteArray) {
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Save changes?")
            .setMessage("Do you want to save a new marked copy?")
            .setPositiveButton("Save") { _, _ ->
                try {
                    // Create a new file name with _marcado before extension
                    val displayName = queryDisplayName(uri) ?: "document.pdf"
                    val dot = displayName.lastIndexOf('.')
                    val base = if (dot > 0) displayName.substring(0, dot) else displayName
                    val ext = if (dot > 0) displayName.substring(dot) else ".pdf"
                    val newName = base + "_marcado" + ext

                    val createIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_TITLE, newName)
                    }
                    // Launch create document synchronously is not possible here; instead create and handle result
                    createFileAndWrite(bytes, createIntent)
                } catch (e: Exception) {
                    Snackbar.make(findViewById(android.R.id.content), "Save failed: ${e.message}", Snackbar.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Discard") { _, _ ->
                // Go back to selection screen (just clear preview and ask to pick again)
                findViewById<android.widget.FrameLayout>(R.id.previewContainer).removeAllViews()
                pickedUri = null
                pickPdf.launch(arrayOf("application/pdf"))
            }
            .setCancelable(true)
            .create()
        dialog.show()
    }
    private val createDoc = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val dataUri = res.data?.data
        if (res.resultCode == RESULT_OK && dataUri != null) {
            try {
                contentResolver.openOutputStream(dataUri, "w").use { out ->
                    if (out == null) throw IOException("No output stream")
                    pendingBytesToSave?.let { out.write(it) }
                    out.flush()
                    Snackbar.make(findViewById(android.R.id.content), "Saved", Snackbar.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Snackbar.make(findViewById(android.R.id.content), "Save failed: ${e.message}", Snackbar.LENGTH_LONG).show()
            } finally {
                pendingBytesToSave = null
            }
        } else {
            pendingBytesToSave = null
        }
    }

    private var pendingBytesToSave: ByteArray? = null
    private fun createFileAndWrite(bytes: ByteArray, intent: Intent) {
        pendingBytesToSave = bytes
        createDoc.launch(intent)
    }
}
