package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.group.GroupStore
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.mesh.PendingInvite

/** Undangan grup dari HP di sekitar: tampilkan pengundang dan kode konfirmasi, lalu terima atau tolak. */
class InviteActivity : Activity(), MeshStore.Listener {

    private var current: PendingInvite? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_invite)
        findViewById<View>(R.id.root).applySystemBarPadding()
        findViewById<View>(R.id.invite_accept).setOnClickListener { accept() }
        findViewById<View>(R.id.invite_decline).setOnClickListener { decline() }
    }

    override fun onStart() {
        super.onStart()
        MeshService.store.addListener(this)
        render()
    }

    override fun onStop() {
        MeshService.store.removeListener(this)
        super.onStop()
    }

    override fun onMeshChanged() = render()

    private fun render() {
        val invite = MeshService.store.invites().firstOrNull()
        if (invite == null) { finish(); return }
        current = invite
        findViewById<TextView>(R.id.invite_text).text =
            getString(R.string.invite_in_text, invite.fromName, invite.fromFingerprint, invite.group.name)
        findViewById<TextView>(R.id.invite_code).text = invite.code
    }

    private fun accept() {
        val invite = current ?: return
        when (app.groups.join(invite.group)) {
            is GroupStore.JoinResult.Joined -> MeshService.groupsChanged()
            is GroupStore.JoinResult.AlreadyMember -> Toast.makeText(this, R.string.join_already, Toast.LENGTH_LONG).show()
        }
        done(invite)
        startActivity(ChatActivity.intent(this, invite.group.id))
    }

    private fun decline() {
        current?.let(::done)
    }

    private fun done(invite: PendingInvite) {
        MeshService.store.removeInvite(invite.msgId)
        app.alerts.inviteHandled(invite.msgId)
    }
}
