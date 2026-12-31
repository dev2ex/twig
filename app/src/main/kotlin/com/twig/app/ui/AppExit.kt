package com.twig.app.ui

import android.app.Activity
import android.content.Context
import com.twig.app.R
import com.twig.app.secure.Secrets
import com.twig.app.share.WebShare
import com.twig.app.ui.index.IndexScanService
import com.twig.app.ui.player.MusicEngine
import com.twig.app.ui.player.MusicUi
import com.twig.app.ui.terminal.TermManager

/**
 * "Lock" and "Quit".
 *
 * The difference between the two is one sentence: **Lock does not interrupt anything
 * in progress**, Quit stops everything.
 *
 * - **Lock** = discard the in-memory DEK and move to the background. Music keeps playing,
 *   terminal sessions stay open, sharing continues, but switching back requires
 *   re-entering the master password. This is exactly what "I'm stepping away for a moment"
 *   calls for. Only meaningful when the master password is enabled — without it, locking
 *   does not require a password, so the menu entry is hidden.
 * - **Quit** = stop everything and close all surfaces.
 *
 * The wording avoids "Sign out": that word reads like logging out of an account
 * (Twig has no accounts); it also avoids "Forgot password" — elsewhere that is usually
 * the entry point to "recover password", which is the opposite meaning. "Lock" pairs
 * with the unlock dialog's "Unlock Twig" — two ends of the same thing.
 */
object AppExit {

    /**
     * Things that quitting would interrupt; the strings here are user-facing copy.
     *
     * If empty, "Quit" does not need to ask again — nothing would be lost, and a
     * confirmation dialog would be an extra step for no reason.
     */
    fun running(ctx: Context): List<String> {
        val out = ArrayList<String>()
        val track = MusicEngine.currentTrack()
        if (track != null && MusicEngine.isPlaying()) {
            out += ctx.getString(R.string.exit_running_music, track.title.ifEmpty { track.name })
        }
        val terms = TermManager.list().size
        if (terms > 0) out += ctx.resources.getQuantityString(R.plurals.exit_running_term, terms, terms)
        WebShare.session?.let { session ->
            if (session.cfg.lan) out += ctx.getString(R.string.exit_running_share)
            if (session.cfg.saf) out += session.safLabel(ctx)
        }
        if (Transfers.active != null) out += ctx.getString(R.string.exit_running_transfer)
        if (IndexScanService.active != null) out += ctx.getString(R.string.index_generate)
        return out
    }

    /** Lock: only discard the DEK and move to the background; leave everything else alone. */
    fun lock(act: Activity) {
        Secrets.lock()
        act.moveTaskToBack(true)
    }

    /**
     * Quit: stop running work, then finish the current task and remove it from Recents.
     *
     * **Does not call `exitProcess`**: `SharedPreferences.apply()` flushes asynchronously,
     * and a hard process kill can drop preferences that were just written. Android
     * manages process reclamation. [Secrets.lock] ensures that the next entry still
     * requires the master password even if Android retains the process.
     */
    fun quit(act: Activity) {
        runCatching { Transfers.active?.cancel() }
        IndexScanService.active?.cancel()
        runCatching { WebShare.stop(act) }
        runCatching { TermManager.closeAll() }
        runCatching { MusicUi.exit(act) }
        Secrets.lock()
        act.finishAndRemoveTask()
    }
}
