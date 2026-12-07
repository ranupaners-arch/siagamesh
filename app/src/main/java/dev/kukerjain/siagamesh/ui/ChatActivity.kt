package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Context
import android.os.Bundle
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
import dev.kukerjain.siagamesh.mesh.ChatMessage
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.mesh.MessageState
import dev.kukerjain.siagamesh.mesh.protocol.Bodies

/** Chat satu ruangan untuk semua HP yang tersambung lewat BLE. */
class ChatActivity : Activity(), MeshStore.Listener {

    private val store get() = MeshService.store
    private lateinit var adapter: MessageAdapter
    private lateinit var status: TextView
    private lateinit var peers: TextView
    private lateinit var empty: View
    private lateinit var input: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        findViewById<View>(R.id.root).applySystemBarPadding()
        status = findViewById(R.id.chat_status)
        peers = findViewById(R.id.chat_peers)
        empty = findViewById(R.id.empty)
        input = findViewById(R.id.input)
        input.filters = arrayOf(android.text.InputFilter.LengthFilter(Bodies.MAX_TEXT_CHARS))

        adapter = MessageAdapter(this)
        findViewById<ListView>(R.id.messages).adapter = adapter
        findViewById<View>(R.id.send).setOnClickListener { send() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }
    }

    override fun onStart() {
        super.onStart()
        store.addListener(this)
        render()
    }

    override fun onStop() {
        store.removeListener(this)
        super.onStop()
    }

    override fun onMeshChanged() = render()

    private fun send() {
        val text = input.text.toString()
        if (text.isBlank()) return
        if (MeshService.sendChat(text)) {
            input.setText("")
        } else {
            Toast.makeText(this, R.string.chat_mesh_off, Toast.LENGTH_LONG).show()
        }
    }

    private fun render() {
        val messages = store.messages()
        adapter.submit(messages)
        empty.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE

        val running = MeshService.running && store.status == MeshStatus.RUNNING
        status.setText(
            when {
                !MeshService.running || store.status == MeshStatus.STOPPED -> R.string.mesh_off
                store.status == MeshStatus.NO_PERMISSION -> R.string.status_no_permission
                store.status == MeshStatus.BLUETOOTH_OFF -> R.string.status_bluetooth_off
                store.status == MeshStatus.UNSUPPORTED -> R.string.status_unsupported
                else -> R.string.mesh_on
            },
        )
        status.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (running) R.drawable.ic_check else R.drawable.ic_warning, 0, 0, 0,
        )

        val connected = store.peers().filter { it.connected }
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
