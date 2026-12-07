package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.group.Group
import dev.kukerjain.siagamesh.group.GroupInvite
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.profile.DeviceId
import dev.kukerjain.siagamesh.profile.ProfileStore

/** Info grup: QR undangan, anggota yang terlihat, dan tombol keluar. */
class GroupInfoActivity : Activity(), MeshStore.Listener {

    private lateinit var group: Group
    private lateinit var members: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val found = intent.getStringExtra(EXTRA_GROUP_ID)?.let { app.groups.get(it) }
        if (found == null) {
            Toast.makeText(this, R.string.group_missing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        group = found
        setContentView(R.layout.activity_group_info)
        findViewById<View>(R.id.root).applySystemBarPadding()
        members = findViewById(R.id.members)

        val me = ProfileStore(this).deviceId
        findViewById<TextView>(R.id.group_title).text = group.name
        findViewById<TextView>(R.id.group_role).text = if (group.isOwner(me)) {
            getString(R.string.group_role_owner)
        } else {
            val owner = MeshService.store.nameOf(group.ownerId)
                ?: getString(R.string.group_role_unknown_owner, DeviceId.pretty(group.ownerId))
            getString(R.string.group_role_member, owner)
        }

        val code = GroupInvite.encode(group)
        findViewById<ImageView>(R.id.qr_image).setImageBitmap(QrCode.encode(code, QR_SIZE))
        findViewById<View>(R.id.copy_invite).setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(getString(R.string.invite_heading), code))
            Toast.makeText(this, R.string.invite_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.open_chat).setOnClickListener {
            startActivity(ChatActivity.intent(this, group.id))
        }
        findViewById<View>(R.id.leave_group).setOnClickListener { confirmLeave() }
    }

    override fun onStart() {
        super.onStart()
        if (::group.isInitialized) {
            MeshService.store.addListener(this)
            renderMembers()
        }
    }

    override fun onStop() {
        MeshService.store.removeListener(this)
        super.onStop()
    }

    override fun onMeshChanged() = renderMembers()

    private fun renderMembers() {
        val list = MeshService.store.members(group.id)
        members.text = if (list.isEmpty()) {
            getString(R.string.members_none)
        } else {
            list.joinToString("\n") {
                val name = it.name ?: getString(R.string.peer_unnamed)
                getString(if (it.connected) R.string.member_connected else R.string.member_offline, name)
            }
        }
    }

    private fun confirmLeave() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.leave_title, group.name))
            .setMessage(R.string.leave_message)
            .setPositiveButton(R.string.leave_confirm) { _, _ ->
                app.groups.remove(group.id)
                MeshService.store.clearGroup(group.id)
                // Kembali ke home, tutup chat dan info grup yang menumpuk.
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                finish()
            }
            .setNegativeButton(R.string.leave_cancel, null)
            .show()
    }

    companion object {
        private const val QR_SIZE = 720
        private const val EXTRA_GROUP_ID = "group_id"

        fun intent(context: Context, groupId: String): Intent =
            Intent(context, GroupInfoActivity::class.java).putExtra(EXTRA_GROUP_ID, groupId)
    }
}
