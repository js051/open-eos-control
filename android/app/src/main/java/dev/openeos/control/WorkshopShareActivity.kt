package dev.openeos.control

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.core.content.IntentCompat
import dev.openeos.control.data.WorkshopLink

internal sealed interface PhotographyShare {
    class Link(val link: WorkshopLink) : PhotographyShare
    class Recipe(val uri: Uri) : PhotographyShare
}

private const val SHARED_WORK = "dev.openeos.control.SHOW_WORKSHOP_LINK"
private const val SHARED_RECIPE = "dev.openeos.control.REVIEW_RECIPE"
private const val JSON_MIME = "application/json"

// Keep the two Android share targets independently switchable.
class WorkshopShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        routeShare(recipe = false)
    }
}

class RecipeShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        routeShare(recipe = true)
    }
}

internal fun Context.setShareTargetVisible(target: Class<out Activity>, enabled: Boolean) {
    packageManager.setComponentEnabledSetting(
        ComponentName(this, target),
        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.DONT_KILL_APP,
    )
}

private fun Activity.routeShare(recipe: Boolean) {
    try {
        val share = parsePhotographyShare(intent, recipe)
        if (share == null) {
            Toast.makeText(this, if (recipe) R.string.workshop_bad_file else R.string.workshop_bad_link, Toast.LENGTH_LONG).show()
            return
        }
        // Rebuild the intent: no caller extras, additional URIs or persistent grants.
        val destination = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            when (share) {
                is PhotographyShare.Link -> {
                    action = SHARED_WORK
                    putExtra(Intent.EXTRA_TEXT, share.link.discussion)
                }
                is PhotographyShare.Recipe -> {
                    action = SHARED_RECIPE
                    setDataAndType(share.uri, JSON_MIME)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }
        try {
            startActivity(destination)
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.workshop_bad_file, Toast.LENGTH_LONG).show()
        }
    } finally {
        finish()
    }
}

internal fun Context.parsePhotographyShare(intent: Intent, recipe: Boolean): PhotographyShare? = runCatching {
    require(intent.action == Intent.ACTION_SEND && intent.data == null && intent.selector == null)
    val clip = intent.clipData
    val item = clip?.let {
        require(it.itemCount == 1)
        it.getItemAt(0)
    }
    require(item?.intent == null)
    if (recipe) {
        require(intent.type == JSON_MIME && intent.getCharSequenceExtra(Intent.EXTRA_TEXT).isNullOrEmpty())
        val uri = requireNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        require(item == null || (item.uri == uri && item.text.isNullOrEmpty() && item.htmlText == null))
        grantedRecipe(intent, uri)
    } else {
        require(intent.type == "text/plain" && !intent.hasExtra(Intent.EXTRA_STREAM) && item?.uri == null)
        val text = requireNotNull(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)).toString()
        val link = requireNotNull(WorkshopLink.parse(text))
        require(item?.text.isNullOrEmpty() || WorkshopLink.parse(item?.text.toString()) == link)
        PhotographyShare.Link(link)
    }
}.getOrNull()

// MainActivity is exported too. Do not trust an action name as proof of a URI grant.
internal fun Context.readRoutedShare(intent: Intent): PhotographyShare? = runCatching {
    require(intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0)
    when (intent.action) {
        SHARED_WORK -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(WorkshopLink::parse)?.let(PhotographyShare::Link)
        SHARED_RECIPE -> {
            require(intent.type == JSON_MIME && intent.clipData == null)
            grantedRecipe(intent, requireNotNull(intent.data))
        }
        else -> null
    }
}.getOrNull()

private fun Context.grantedRecipe(intent: Intent, uri: Uri): PhotographyShare.Recipe {
    require(uri.scheme == "content" && uri.fragment == null)
    val authority = requireNotNull(uri.authority)
    require(authority.isNotBlank() && authority == uri.encodedAuthority && '@' !in authority)
    require(authority != "$packageName.camera_import")
    require(packageManager.resolveContentProvider(authority, 0)?.applicationInfo?.uid != Process.myUid())
    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    val forbidden = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
    require(intent.flags and read != 0 && intent.flags and forbidden == 0)
    require(checkUriPermission(uri, Process.myPid(), Process.myUid(), read) == PackageManager.PERMISSION_GRANTED)
    return PhotographyShare.Recipe(uri)
}
