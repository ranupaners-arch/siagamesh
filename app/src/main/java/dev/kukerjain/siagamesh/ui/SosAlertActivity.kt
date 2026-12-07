package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStore
import java.text.DateFormat
import java.util.Date

/**
 * Layar penuh untuk SOS yang masuk. Tampil di atas layar kunci dan menyalakan layar.
 * Alarm (suara + getar) dipegang [dev.kukerjain.siagamesh.mesh.Alerts], bukan activity ini,
 * jadi tetap bunyi walau layar ini ditutup, sampai tiap SOS dimatikan.
 */
class SosAlertActivity : Activity(), MeshStore.Listener {

    private lateinit var sender: TextView
    private lateinit var detail: TextView
    private lateinit var more: TextView
    private var currentGroupId: String? = null
    private var currentMsgId = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        setContentView(R.layout.activity_sos_alert)
        findViewById<View>(R.id.root).applySystemBarPadding()
        sender = findViewById(R.id.sos_sender)
        detail = findViewById(R.id.sos_detail)
        more = findViewById(R.id.sos_more)
        findViewById<View>(R.id.sos_dismiss).setOnClickListener { dismissCurrent() }
        findViewById<View>(R.id.sos_open_chat).setOnClickListener {
            val groupId = currentGroupId
            if (groupId != null && app.groups.get(groupId) != null) {
                dismissCurrent()
                startActivity(ChatActivity.intent(this, groupId))
                finish()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render()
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

    private fun dismissCurrent() {
        val groupId = currentGroupId ?: return
        app.alerts.dismissSos(groupId, currentMsgId)
    }

    private fun render() {
        val alerts = MeshService.store.incomingSos()
        val top = alerts.firstOrNull()
        if (top == null) { finish(); return }
        currentGroupId = top.groupId
        currentMsgId = top.msgId
        val groupName = app.groups.get(top.groupId)?.name.orEmpty()
        sender.text = getString(R.string.sos_from, top.senderName)
        detail.text = getString(
            R.string.sos_detail, groupName, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(top.timestamp)),
        )
        more.text = getString(R.string.sos_more, alerts.size - 1)
        more.visibility = if (alerts.size > 1) View.VISIBLE else View.GONE
    }

    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
