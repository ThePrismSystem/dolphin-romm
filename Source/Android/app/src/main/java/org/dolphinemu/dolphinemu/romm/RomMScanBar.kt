// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.viewpager.widget.ViewPager
import io.github.theprismsystem.romm.RomMManager
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.ui.platform.PlatformTab
import org.dolphinemu.dolphinemu.ui.theme.DolphinTheme

/** A slim bar under the game grid's tabs while Dolphin reads the selected tab's new RomM games. */
object RomMScanBar {
    @JvmStatic
    fun attach(view: ComposeView, tabs: ViewPager) {
        val tab = mutableStateOf(PlatformTab.fromPosition(tabs.currentItem))
        tabs.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                tab.value = PlatformTab.fromPosition(position)
            }
        })
        view.setContent { DolphinTheme { ScanBar(tab.value) } }
    }
}

@Composable
private fun ScanBar(tab: PlatformTab) {
    val scan by RomMManager.scan.collectAsState()
    val progress = scan?.byTab?.get(tab.name) ?: return
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            stringResource(R.string.romm_scan_progress, progress.read, progress.total),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(
            progress = { progress.fraction },
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp).height(3.dp),
        )
    }
}
