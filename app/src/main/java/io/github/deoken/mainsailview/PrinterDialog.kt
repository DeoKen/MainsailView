package io.github.deoken.mainsailview

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Adds or edits a printer. A DialogFragment, so it stays open, with what was typed, when the
 * phone is rotated or folded.
 */
class PrinterDialog : DialogFragment() {

    companion object {
        const val RESULT = "printers_changed"
        private const val ARG_ID = "id"

        fun add() = PrinterDialog()
        fun edit(printer: Printer) = PrinterDialog().apply { arguments = bundleOf(ARG_ID to printer.id) }
    }

    private lateinit var content: View
    private val nameInput get() = content.findViewById<TextInputEditText>(R.id.nameInput)
    private val urlInput get() = content.findViewById<TextInputEditText>(R.id.urlInput)
    private val urlLayout get() = content.findViewById<TextInputLayout>(R.id.urlLayout)
    private val address get() = urlInput.text?.toString()?.trim().orEmpty()

    private fun existing(): Printer? = arguments?.getString(ARG_ID)?.let { id -> Prefs.printers(requireContext()).firstOrNull { it.id == id } }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val existing = existing()
        content = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_printer, null)
        if (savedInstanceState == null) { // otherwise Android restores what was typed
            nameInput.setText(existing?.name.orEmpty())
            urlInput.setText(existing?.url.orEmpty())
        }
        val result = content.findViewById<TextView>(R.id.testResult)
        val testButton = content.findViewById<View>(R.id.testConnection)
        urlInput.doAfterTextChanged {
            urlLayout.error = null
            result.visibility = View.GONE
        }
        testButton.setOnClickListener {
            if (!hasAddress()) return@setOnClickListener
            val tested = address
            testButton.isEnabled = false
            showResult(result, getString(R.string.testing), ok = true)
            PrinterStatus.test(requireContext(), tested) { message, ok ->
                testButton.isEnabled = true
                if (isAdded && address == tested) showResult(result, message, ok)
            }
        }
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (existing == null) R.string.add_printer else R.string.edit_printer)
            .setView(content)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
        if (existing != null) builder.setNeutralButton(R.string.delete, null)
        return builder.create()
    }

    override fun onStart() {
        super.onStart()
        // Set here rather than in the builder so these buttons don't close the dialog by themselves.
        val dialog = dialog as AlertDialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { confirmDelete() }
    }

    private fun showResult(view: TextView, message: String, ok: Boolean) {
        view.text = message
        view.setTextColor(
            MaterialColors.getColor(
                view, if (ok) com.google.android.material.R.attr.colorOnSurfaceVariant else androidx.appcompat.R.attr.colorError
            )
        )
        view.visibility = View.VISIBLE
    }

    private fun hasAddress(): Boolean {
        if (address.isEmpty()) urlLayout.error = getString(R.string.address_required)
        return address.isNotEmpty()
    }

    private fun save() {
        if (!hasAddress()) return
        val context = requireContext()
        val printers = Prefs.printers(context).toMutableList()
        val index = arguments?.getString(ARG_ID)?.let { id -> printers.indexOfFirst { it.id == id } } ?: -1
        val name = nameInput.text?.toString()?.trim()?.ifEmpty { null }
            ?: getString(R.string.printer_default_name, (if (index >= 0) index else printers.size) + 1)
        if (index >= 0) printers[index] = printers[index].copy(name = name, url = address)
        else printers.add(Prefs.newPrinter(name, address))
        close(printers)
    }

    private fun confirmDelete() {
        val printer = existing() ?: return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.delete_printer, printer.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                close(Prefs.printers(requireContext()).filter { it.id != printer.id })
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun close(printers: List<Printer>) {
        Prefs.savePrinters(requireContext(), printers)
        parentFragmentManager.setFragmentResult(RESULT, Bundle.EMPTY)
        dismiss()
    }
}
