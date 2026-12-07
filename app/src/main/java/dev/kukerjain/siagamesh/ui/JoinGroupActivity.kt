package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.group.GroupInvite
import dev.kukerjain.siagamesh.group.GroupStore
import dev.kukerjain.siagamesh.mesh.MeshService

/** Gabung grup lewat QR (kamera) atau kode undangan yang ditempel. */
class JoinGroupActivity : Activity() {

    private lateinit var input: EditText
    private lateinit var error: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_join_group)
        findViewById<View>(R.id.root).applySystemBarPadding()
        input = findViewById(R.id.invite_input)
        error = findViewById(R.id.join_error)
        findViewById<View>(R.id.scan_button).setOnClickListener {
            startActivityForResult(Intent(this, QrScanActivity::class.java), REQUEST_SCAN)
        }
        findViewById<View>(R.id.join_button).setOnClickListener { join(input.text.toString()) }
    }

    @Deprecated("Framework Activity tanpa AndroidX")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SCAN && resultCode == RESULT_OK) {
            data?.getStringExtra(QrScanActivity.EXTRA_TEXT)?.let(::join)
        }
    }

    private fun join(text: String) {
        when (val decoded = GroupInvite.decode(text)) {
            GroupInvite.Result.Invalid -> {
                error.setText(R.string.join_error_invalid)
                error.visibility = View.VISIBLE
            }
            is GroupInvite.Result.Valid -> {
                error.visibility = View.GONE
                val group = when (val result = app.groups.join(decoded.group)) {
                    is GroupStore.JoinResult.Joined -> {
                        MeshService.groupsChanged()
                        result.group
                    }
                    is GroupStore.JoinResult.AlreadyMember -> {
                        Toast.makeText(this, R.string.join_already, Toast.LENGTH_LONG).show()
                        result.group
                    }
                }
                startActivity(ChatActivity.intent(this, group.id))
                finish()
            }
        }
    }

    private companion object {
        const val REQUEST_SCAN = 20
    }
}
