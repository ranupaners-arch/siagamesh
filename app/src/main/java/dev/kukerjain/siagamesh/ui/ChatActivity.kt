package dev.kukerjain.siagamesh.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.view.HapticFeedbackConstants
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
import dev.kukerjain.siagamesh.mesh.MeshEngine
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus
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
    private lateinit var sosButton: Button
    private lateinit var absenButton: Button
    private lateinit var sosStatusBox: View
    private lateinit var sosStatus: TextView
    private lateinit var sosCancel: View
    private val holdHandler = Handler(Looper.getMainLooper())
    private var holdFired = false
    private val holdDone = Runnable {
        holdFired = true
        sosButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        sosButton.setText(R.string.sos_button)
        sosButton.isPressed = false
        confirmSos()
    }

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

        sosButton = findViewById(R.id.sos_button)
        absenButton = findViewById(R.id.absen_button)
        sosStatusBox = findViewById(R.id.sos_status_box)
        sosStatus = findViewById(R.id.sos_status)
        sosCancel = findViewById(R.id.sos_cancel)
        setupSosButton()
        sosCancel.setOnClickListener { MeshService.cancelSos(group.id) }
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
        holdHandler.removeCallbacks(holdDone)
        super.onStop()
    }

    /**
     * Tekan tahan [SOS_HOLD_MS] untuk memicu, supaya tidak terkirim karena salah sentuh.
     * Pengguna pembaca layar tidak bisa menahan: bagi mereka ketuk dua kali langsung membuka konfirmasi.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupSosButton() {
        sosButton.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdFired = false
                    v.isPressed = true
                    sosButton.setText(R.string.sos_holding)
                    holdHandler.postDelayed(holdDone, SOS_HOLD_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdHandler.removeCallbacks(holdDone)
                    v.isPressed = false
                    sosButton.setText(R.string.sos_button)
                    if (event.actionMasked == MotionEvent.ACTION_UP && !holdFired) {
                        Toast.makeText(this, R.string.sos_hint, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            true
        }
        sosButton.setOnClickListener {
            if (getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) confirmSos()
            else Toast.makeText(this, R.string.sos_hint, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmSos() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.sos_confirm_title, group.name))
            .setMessage(R.string.sos_confirm_message)
            .setPositiveButton(R.string.sos_confirm_send) { _, _ ->
                when (MeshService.sendSos(group.id)) {
                    MeshEngine.SosResult.SENT -> Unit
                    MeshEngine.SosResult.ALREADY_ACTIVE -> toast(R.string.sos_already)
                    MeshEngine.SosResult.MESH_OFF -> toast(R.string.sos_mesh_off)
                    MeshEngine.SosResult.GROUP_MISSING -> toast(R.string.group_missing)
                }
            }
            .setNegativeButton(R.string.sos_confirm_cancel, null)
            .show()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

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

        renderSos()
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

    private fun renderSos() {
        val sos = store.outgoingSos(group.id)
        if (sos == null) { sosStatusBox.visibility = View.GONE; return }
        sosStatusBox.visibility = View.VISIBLE
        val n = sos.ackers.size
        sosStatus.text = when {
            sos.active && n == 0 -> getString(R.string.sos_sent_none)
            sos.active -> getString(R.string.sos_sent_count, n)
            n == 0 -> getString(R.string.sos_ended_none)
            else -> getString(R.string.sos_ended_count, n)
        }
        sosCancel.visibility = if (sos.active) View.VISIBLE else View.GONE
    }

    /** Beri tanda bila ada absen dari ketua yang belum dijawab. */
    private fun renderAbsenButton() {
        val poll = store.poll(group.id)
        val unanswered = poll != null && poll.ownerId != ProfileStore(this).deviceId && poll.mine == null
        absenButton.setText(if (unanswered) R.string.absen_button_new else R.string.absen_button)
    }

    companion object {
        private const val SOS_HOLD_MS = 1000L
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
