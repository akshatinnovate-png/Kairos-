package com.kairos.assistant.services

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.kairos.assistant.assist.KairosVoiceService
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.ui.OverlayActivity

class AskTileService : TileService() {
    override fun onStartListening() { qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() } }
    override fun onClick() {
        // Default assistant → real assist session with screen capture
        if (KairosVoiceService.show(this, select = false)) return
        val i = Intent(this, OverlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 1, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}

class PauseTileService : TileService() {
    override fun onStartListening() = render()
    override fun onClick() {
        val p = Prefs(this); p.paused = !p.paused
        if (p.paused) WakeWordService.stop(this) else if (p.wakeEnabled) WakeWordService.offerResume(this) // mic services must start from the foreground
        render()
    }
    private fun render() {
        val t = qsTile ?: return
        val paused = Prefs(this).paused
        t.state = if (paused) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = if (paused) "Kairos paused" else "Pause Kairos"
        t.updateTile()
    }
}
