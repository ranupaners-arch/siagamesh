package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.profile.DisplayName
import dev.kukerjain.siagamesh.profile.ProfileStore

/** Buat grup baru; pembuatnya jadi ketua. Setelah jadi, langsung tampilkan QR undangan. */
class CreateGroupActivity : Activity() {

    private lateinit var nameInput: EditText
    private lateinit var nameError: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_create_group)
        findViewById<View>(R.id.root).applySystemBarPadding()
        nameInput = findViewById(R.id.group_name)
        nameError = findViewById(R.id.group_name_error)
        findViewById<View>(R.id.create_button).setOnClickListener { create() }
        nameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { create(); true } else false
        }
    }

    private fun create() {
        when (val result = DisplayName.validate(nameInput.text.toString())) {
            is DisplayName.Result.Valid -> {
                nameError.visibility = View.GONE
                val group = app.groups.create(result.name, ProfileStore(this).deviceId, app.identity.publicKey)
                MeshService.groupsChanged()
                startActivity(GroupInfoActivity.intent(this, group.id))
                finish()
            }
            DisplayName.Result.Empty -> showError(getString(R.string.group_name_error_empty))
            DisplayName.Result.TooLong -> showError(getString(R.string.group_name_error_too_long, DisplayName.MAX_LENGTH))
        }
    }

    private fun showError(message: String) {
        nameError.text = message
        nameError.visibility = View.VISIBLE
        nameInput.requestFocus()
    }
}
