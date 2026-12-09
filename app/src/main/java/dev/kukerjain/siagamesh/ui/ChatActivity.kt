package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.group.Group
import dev.kukerjain.siagamesh.mesh.ChatMessage
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.mesh.MessageState
import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.profile.ProfileStore

/** Chat satu grup. Pesan terenkripsi dengan channel key grup dan dikirim ke anggota yang tersambung lewat BLE. */
class ChatActivity : Activity(), MeshStore.Listener {

    private val store get() = MeshService.store
    private lateinit var group: Group
    private lateinit var adapter: MessageAdapter
    private lateinit var status: TextView
    private lateinit var peers: TextView
    private lateinit var empty: View
    private lateinit var input: EditText
    private lateinit var absenButton: Button
    private lateinit var sos: SosControl

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val found = intent.getStringExtra(EXTRA_GROUP_ID)?.let { app.groups.get(it) }
        if (found == null) {
            Toast.makeText(this, R.string.group_missing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        group = found
        setContentView(R.layout.activity_chat)
        findViewById<View>(R.id.root).applySystemBarPadding()
        findViewById<TextView>(R.id.chat_title).text = group.name
        findViewById<View>(R.id.group_info).setOnClickListener {
            startActivity(GroupInfoActivity.intent(this, group.id))
        }
        status = findViewById(R.id.chat_status)
        peers = findViewById(R.id.chat_peers)
        empty = findViewById(R.id.empty)
        input = findViewById(R.id.input)
        input.filters = arrayOf(android.text.InputFilter.LengthFilter(Bodies.MAX_TEXT_CHARS))

        absenButton = findViewById(R.id.absen_button)
        sos = SosControl(
            this, findViewById(R.id.sos_button), findViewById(R.id.sos_status_box),
            findViewById(R.id.sos_status), findViewById(R.id.sos_cancel),
        )
        sos.attach()
        absenButton.setOnClickListener { startActivity(AbsenActivity.intent(this, group.id)) }

        adapter = MessageAdapter(this)
        findViewById<ListView>(R.id.messages).adapter = adapter
        findViewById<View>(R.id.send).setOnClickListener { send() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::group.isInitialized) return
        // Grup bisa hilang bila ditinggalkan dari layar info.
        if (app.groups.get(group.id) == null) { finish(); return }
        store.addListener(this)
        render()
    }

    override fun onStop() {
        store.removeListener(this)
        if (::sos.isInitialized) sos.detach()
        super.onStop()
    }

    override fun onMeshChanged() = render()

    private fun send() {
        val text = input.text.toString()
        if (text.isBlank()) return
        if (MeshService.sendChat(group.id, text)) {
            input.setText("")
        } else {
            Toast.makeText(this, R.string.chat_mesh_off, Toast.LENGTH_LONG).show()
        }
    }

    private fun render() {
        val messages = store.messages(group.id)
        adapter.submit(messages)
        empty.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE

        MeshStatusText.apply(status)
        sos.render()
        renderAbsenButton()

        val connected = store.members(group.id).filter { it.connected }
        peers.text = if (connected.isEmpty()) {
            getString(R.string.peers_none)
        } else {
            getString(
                R.string.peers_connected,
                connected.size,
                connected.joinToString(", ") { it.name ?: getString(R.string.peer_unnamed) },
            )
        }
    }

    /** Beri tanda bila ada absen dari ketua yang belum dijawab. */
    private fun renderAbsenButton() {
        val poll = store.poll(group.id)
        val unanswered = poll != null && poll.ownerId != ProfileStore(this).deviceId && poll.mine == null
        absenButton.setText(if (unanswered) R.string.absen_button_new else R.string.absen_button)
    }

    companion object {
        private const val EXTRA_GROUP_ID = "group_id"

        fun intent(context: Context, groupId: String): Intent =
            Intent(context, ChatActivity::class.java).putExtra(EXTRA_GROUP_ID, groupId)
    }

    private class MessageAdapter(private val context: Context) : BaseAdapter() {
        private var items: List<ChatMessage> = emptyList()

        fun submit(list: List<ChatMessage>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].msgId

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_message, parent, false)
            val m = items[position]
            view.findViewById<TextView>(R.id.sender).text =
                if (m.mine) context.getString(R.string.chat_me) else m.senderName
            view.findViewById<TextView>(R.id.text).text = m.text
            val state = view.findViewById<TextView>(R.id.state)
            val label = when (m.state) {
                MessageState.SENDING -> R.string.msg_sending
                MessageState.DELIVERED -> R.string.msg_delivered
                MessageState.FAILED -> R.string.msg_failed
                MessageState.RECEIVED -> 0
            }
            if (label == 0) state.visibility = View.GONE else { state.visibility = View.VISIBLE; state.setText(label) }
            // Pesan sendiri diberi jarak di kiri, pesan orang lain di kanan.
            val gap = (48 * context.resources.displayMetrics.density).toInt()
            (view.findViewById<View>(R.id.bubble).layoutParams as FrameLayout.LayoutParams).apply {
                marginStart = if (m.mine) gap else 0
                marginEnd = if (m.mine) 0 else gap
            }
            return view
        }
    }
}
