package com.goldsky.ssp.ourea

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goldsky.ssp.feature.retail.viewmodel.RetailViewModel
import kotlinx.coroutines.delay

/**
 * Where a code from a keyboard-mode barcode scanner goes (MainActivity.dispatchKeyEvent).
 * Set by the selling screen while it is showing and nothing is being paid; null = the
 * scanner's keys are ordinary typing.
 */
object OureaScanner {
    @Volatile var sink: ((String) -> Unit)? = null
}

/** Registers [onCode] as the scanner's target while this is composed and [enabled]. */
@Composable
fun OureaScanTarget(enabled: Boolean, onCode: (String) -> Unit) {
    val latest by rememberUpdatedState(onCode)
    DisposableEffect(enabled) {
        val mine: (String) -> Unit = { latest(it) }
        if (enabled) OureaScanner.sink = mine
        onDispose { if (OureaScanner.sink === mine) OureaScanner.sink = null }
    }
}

/** "Added: Milk 2L" / "Not found: 0123..." over the product grid for a few seconds after each scan. */
@Composable
fun OureaScanBanner(viewModel: RetailViewModel, modifier: Modifier = Modifier) {
    val last by viewModel.lastScan.collectAsState()
    var shown by remember { mutableStateOf<RetailViewModel.ScanFeedback?>(null) }
    LaunchedEffect(last) {
        shown = last
        if (last != null) { delay(3500); shown = null }
    }
    AnimatedVisibility(visible = shown != null, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        val s = shown ?: return@AnimatedVisibility
        val found = s.productName != null
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(if (found) Color(0xFF1E7F4F) else Color(0xFFB3261E))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(if (found) Icons.Default.CheckCircle else Icons.Default.ErrorOutline, null, tint = Color.White, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                if (found) stringResource(R.string.ourea_scan_added, s.productName!!)
                else stringResource(R.string.ourea_scan_not_found, s.barcode),
                color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold
            )
        }
    }
}
