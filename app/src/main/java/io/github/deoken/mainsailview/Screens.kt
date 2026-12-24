package io.github.deoken.mainsailview

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceManager
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

enum class ScreenRole { MAIN, COVER }

/**
 * Tells a foldable's cover screen from its main screen by the fold itself: Jetpack
 * WindowManager reports a FoldingFeature only while the app's window spans the hinge,
 * which on a Flip happens on the main screen and never on the cover screen. Screen sizes
 * proved unreliable for this (Samsung reports cover-screen sizes that don't match).
 *
 * Android never reports the fold to split-screen, pop-up and picture-in-picture windows, so
 * there "no fold" says nothing: those count as the main screen, unless the window is on a
 * display other than the phone's default one.
 */
object Screens {
    private const val KEY_FOLD_SEEN = "fold_seen"

    // Going in or out of split-screen, the fold and the window mode change moments apart.
    private const val SETTLE_MS = 400L

    /** The screen the app is on, as last reported by any watching activity. */
    @Volatile
    var role = ScreenRole.MAIN
        private set

    /** Whether the window currently spans the fold, for display in Settings. */
    var foldVisible = false
        private set

    /** Whether the window shares the screen (split-screen, pop-up), for display in Settings. */
    var multiWindow = false
        private set

    private var lastLogged = ""

    /**
     * Follows the fold and the window mode while [activity] is started, updating [role] and
     * calling [onChange] on every report (the first arrives right after the activity starts).
     */
    fun watch(activity: ComponentActivity, onChange: (ScreenRole) -> Unit) {
        val windowChanges = MutableStateFlow(0)
        activity.addOnConfigurationChangedListener { windowChanges.value++ }
        activity.addOnMultiWindowModeChangedListener { windowChanges.value++ }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var first = true
                WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity)
                    .combine(windowChanges) { info, _ -> info.displayFeatures.any { it is FoldingFeature } }
                    .collectLatest { fold ->
                        if (!fold && !first) delay(SETTLE_MS)
                        first = false
                        if (update(activity, fold)) onChange(role)
                    }
            }
        }
    }

    /** Returns false if the current window doesn't tell which screen this is (picture-in-picture). */
    private fun update(activity: ComponentActivity, fold: Boolean): Boolean {
        if (activity.isInPictureInPictureMode) return false
        foldVisible = fold
        multiWindow = activity.isInMultiWindowMode
        val sp = PreferenceManager.getDefaultSharedPreferences(activity)
        if (fold) sp.edit { putBoolean(KEY_FOLD_SEEN, true) }
        role = when {
            fold || !isFoldable(activity) -> ScreenRole.MAIN
            multiWindow && onDefaultDisplay(activity) -> ScreenRole.MAIN
            else -> ScreenRole.COVER
        }
        // A shared screen's width isn't the screen's.
        if (!multiWindow) sp.edit { putInt(widthKey(role), activity.resources.configuration.screenWidthDp) }

        val seen = "On the ${role.name.lowercase()} screen" + if (multiWindow) ", in split-screen or a pop-up window" else ""
        if (seen != lastLogged && isFoldable(activity)) Diag.log(seen)
        lastLogged = seen
        return true
    }

    private fun onDefaultDisplay(activity: ComponentActivity): Boolean {
        val display = if (Build.VERSION.SDK_INT >= 30) {
            activity.display
        } else {
            @Suppress("DEPRECATION") activity.windowManager.defaultDisplay
        }
        return display == null || display.displayId == Display.DEFAULT_DISPLAY
    }

    /** A hinge sensor, or a fold seen at least once, marks the phone as a foldable. */
    fun isFoldable(context: Context): Boolean {
        val hinge = Build.VERSION.SDK_INT >= 30 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
        return hinge || PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY_FOLD_SEEN, false)
    }

    /** Last seen window width (dp) on the screen with [role], or null if not seen yet. */
    fun widthDp(context: Context, role: ScreenRole): Int? {
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        return if (sp.contains(widthKey(role))) sp.getInt(widthKey(role), 0) else null
    }

    private fun widthKey(role: ScreenRole) = "screen_width_dp_${role.name.lowercase()}"
}
