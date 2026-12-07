package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.group.Group
import dev.kukerjain.siagamesh.mesh.AbsenStatus
import dev.kukerjain.siagamesh.mesh.AbsenSummary
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.profile.DeviceId
import dev.kukerjain.siagamesh.profile.ProfileStore
import java.text.DateFormat
import java.util.Date

/** Absen satu grup. Ketua mengirim dan melihat hitungan; anggota menjawab Aman atau Butuh bantuan. */
class AbsenActivity : Activity(), MeshStore.Listener {

    private lateinit var group: Group
    private var isOwner = false
    private val store get() = MeshService.store

    private lateinit var info: TextView
    private lateinit var memberSection: View
    private lateinit var ownerSection: View
    private lateinit var myReply: TextView
    private lateinit var startButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val found = intent.getStringExtra(EXTRA_GROUP_ID)?.let { app.groups.get(it) }
        if (found == null) {
            Toast.makeText(this, R.string.group_missing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        group = found
        isOwner = group.isOwner(ProfileStore(this).deviceId)
        setContentView(R.layout.activity_absen)
        findViewById<View>(R.id.root).applySystemBarPadding()
        findViewById<TextView>(R.id.absen_title).text = getString(R.string.absen_title, group.name)
        info = findViewById(R.id.absen_info)
        memberSection = findViewById(R.id.member_section)
        ownerSection = findViewById(R.id.owner_section)
        myReply = findViewById(R.id.my_reply)
        startButton = findViewById(R.id.start_absen)
        memberSection.visibility = if (isOwner) View.GONE else View.VISIBLE
        ownerSection.visibility = if (isOwner) View.VISIBLE else View.GONE

        startButton.setOnClickListener {
            if (!MeshService.startAbsen(group.id)) {
                Toast.makeText(this, R.string.absen_mesh_off, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<View>(R.id.reply_safe).setOnClickListener { reply(AbsenStatus.SAFE) }
        findViewById<View>(R.id.reply_help).setOnClickListener { reply(AbsenStatus.NEED_HELP) }
    }

    override fun onStart() {
        super.onStart()
        if (!::group.isInitialized) return
        if (app.groups.get(group.id) == null) { finish(); return }
        store.addListener(this)
        render()
    }

    override fun onStop() {
        store.removeListener(this)
        super.onStop()
    }

    override fun onMeshChanged() = render()

    private fun reply(status: AbsenStatus) {
        val poll = store.poll(group.id) ?: return
        MeshService.replyAbsen(group.id, poll.pollId, status)
    }

    private fun time(millis: Long) = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))

    private fun render() {
        val poll = store.poll(group.id)
        if (isOwner) renderOwner(poll) else renderMember(poll)
    }

    private fun renderMember(poll: dev.kukerjain.siagamesh.mesh.Poll?) {
        val buttons = listOf(findViewById<View>(R.id.reply_safe), findViewById(R.id.reply_help))
        if (poll == null) {
            info.setText(R.string.absen_none_member)
            buttons.forEach { it.visibility = View.GONE }
            myReply.visibility = View.GONE
            return
        }
        info.text = getString(R.string.absen_info_member, poll.ownerName, time(poll.startedAt))
        buttons.forEach { it.visibility = View.VISIBLE }
        myReply.visibility = View.VISIBLE
        myReply.setText(
            when (poll.mine) {
                null -> R.string.absen_mine_none
                AbsenStatus.SAFE -> if (poll.mineDelivered) R.string.absen_mine_safe_sent else R.string.absen_mine_safe_wait
                AbsenStatus.NEED_HELP -> if (poll.mineDelivered) R.string.absen_mine_help_sent else R.string.absen_mine_help_wait
            },
        )
    }

    private fun renderOwner(poll: dev.kukerjain.siagamesh.mesh.Poll?) {
        val box = findViewById<View>(R.id.summary_box)
        startButton.setText(if (poll == null) R.string.absen_start else R.string.absen_start_again)
        if (poll == null) {
            info.setText(R.string.absen_none_owner)
            box.visibility = View.GONE
            return
        }
        info.text = getString(R.string.absen_info_owner, time(poll.startedAt))
        box.visibility = View.VISIBLE
        val summary = AbsenSummary.compute(store.members(group.id).map { it.id }, poll.replies)
        fill(R.id.summary_help, R.id.summary_help_names, R.string.absen_sum_help, summary.needHelp)
        fill(R.id.summary_safe, R.id.summary_safe_names, R.string.absen_sum_safe, summary.safe)
        fill(R.id.summary_pending, R.id.summary_pending_names, R.string.absen_sum_pending, summary.pending)
    }

    private fun fill(headingId: Int, namesId: Int, label: Int, ids: List<String>) {
        findViewById<TextView>(headingId).text = getString(label, ids.size)
        val names = findViewById<TextView>(namesId)
        names.text = ids.joinToString(", ") { store.nameOf(it) ?: DeviceId.pretty(it) }
        names.visibility = if (ids.isEmpty()) View.GONE else View.VISIBLE
    }

    companion object {
        private const val EXTRA_GROUP_ID = "group_id"

        fun intent(context: Context, groupId: String): Intent =
            Intent(context, AbsenActivity::class.java).putExtra(EXTRA_GROUP_ID, groupId)
    }
}
