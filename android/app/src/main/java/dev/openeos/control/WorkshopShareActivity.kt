package dev.openeos.control

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import dev.openeos.control.data.WorkshopLink

// A user-initiated share carries just a canonical link. Never forward caller grants, extras or attachments.
class WorkshopShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val raw = if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain")
                runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull() else null
            val link = raw?.let(WorkshopLink::parse)
            if (link == null) {
                Toast.makeText(this, R.string.workshop_bad_link, Toast.LENGTH_LONG).show()
            } else {
                startActivity(Intent(this, MainActivity::class.java).apply {
                    action = SHARED_WORK
                    putExtra(Intent.EXTRA_TEXT, link.discussion)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
            }
        } finally {
            finish()
        }
    }

    companion object {
        internal const val SHARED_WORK = "dev.openeos.control.SHOW_WORKSHOP_LINK"

        internal fun setVisible(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, WorkshopShareActivity::class.java),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}
