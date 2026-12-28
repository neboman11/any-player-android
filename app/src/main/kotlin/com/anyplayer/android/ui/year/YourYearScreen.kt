package com.anyplayer.android.ui.year

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anyplayer.android.ui.components.Artwork
import com.anyplayer.android.ui.components.LocalSnackbarHostState
import java.io.File
import java.io.IOException
import java.text.NumberFormat
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun YourYearRoute(onClose: () -> Unit, viewModel: YourYearViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    YourYearScreen(state, onClose, viewModel::load, viewModel::selectYear)
}

@Composable
internal fun YourYearScreen(state: YourYearUi, onClose: () -> Unit, onRetry: () -> Unit, onYear: (Int) -> Unit) {
    when (state) {
        is YourYearUi.Ready -> Story(state, onClose, onYear)
        else -> Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                CloseButton(onClose)
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when (state) {
                        YourYearUi.Loading -> CircularProgressIndicator()
                        is YourYearUi.Failed -> {
                            Text(state.message, style = MaterialTheme.typography.bodyLarge)
                            Button(onClick = onRetry) { Text("Try again") }
                        }
                        is YourYearUi.Empty -> {
                            Text("Nothing played in ${state.year} yet", style = MaterialTheme.typography.headlineSmall)
                            Text("Songs you play in Any Player show up here a moment after they finish.", style = MaterialTheme.typography.bodyLarge)
                            YearChips(state.year, state.years, onYear)
                        }
                        is YourYearUi.Ready -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun Story(state: YourYearUi.Ready, onClose: () -> Unit, onYear: (Int) -> Unit) {
    var page by rememberSaveable(state.year) { mutableIntStateOf(0) }
    val current = page.coerceIn(state.cards.indices)
    val next = { if (current < state.cards.lastIndex) page = current + 1 }
    val previous = { if (current > 0) page = current - 1 }
    val onNext by rememberUpdatedState(next)
    val onPrevious by rememberUpdatedState(previous)
    val (background, content) = pageColors(current)
    val layer = rememberGraphicsLayer()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val snackbar = LocalSnackbarHostState.current

    Surface(color = background, contentColor = content, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    .clearAndSetSemantics { contentDescription = "Page ${current + 1} of ${state.cards.size}" },
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                state.cards.indices.forEach { index ->
                    Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(content.copy(alpha = if (index <= current) 1f else 0.3f)))
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(state.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (state.cards[current] is YearCard.Summary) IconButton(onClick = {
                    scope.launch {
                        try { share(context, layer.toImageBitmap().asAndroidBitmap(), state.year) }
                        catch (_: IOException) { snackbar.showSnackbar("Couldn't create the image") }
                        catch (_: ActivityNotFoundException) { snackbar.showSnackbar("No app can share this image") }
                    }
                }) { Icon(Icons.Filled.Share, contentDescription = "Share") }
                CloseButton(onClose)
            }
            Crossfade(
                current,
                Modifier.weight(1f).fillMaxWidth().testTag("your_year_page")
                    .pointerInput(Unit) { detectTapGestures { if (it.x < size.width / 3) onPrevious() else onNext() } }
                    .semantics {
                        onClick("Next page") { onNext(); true }
                        customActions = listOf(CustomAccessibilityAction("Previous page") { onPrevious(); true })
                    },
                label = "page",
            ) { index ->
                // Crossfade may still show a page of the year shown before.
                val card = state.cards.getOrNull(index) ?: return@Crossfade
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (card is YearCard.Summary) SummaryCard(card, state.title, Modifier.drawWithContent {
                        layer.record { this@drawWithContent.drawContent() }
                        drawLayer(layer)
                    }.background(background)) else Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Page(card)
                        if (index == 0) YearChips(state.year, state.years, onYear)
                    }
                }
            }
        }
    }
}

@Composable
private fun pageColors(page: Int): Pair<Color, Color> = with(MaterialTheme.colorScheme) {
    when (page % 3) {
        0 -> primaryContainer to onPrimaryContainer
        1 -> tertiaryContainer to onTertiaryContainer
        else -> secondaryContainer to onSecondaryContainer
    }
}

@Composable
private fun Page(card: YearCard) {
    when (card) {
        is YearCard.Minutes -> {
            Text("You listened for", style = MaterialTheme.typography.headlineSmall)
            Text(count(card.minutes), style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.Bold)
            Text(if (card.minutes == 1L) "minute" else "minutes", style = MaterialTheme.typography.headlineSmall)
            Text("${plural(card.plays, "play")} of ${plural(card.songs, "song")} by ${plural(card.artists, "artist")}",
                style = MaterialTheme.typography.bodyLarge)
        }
        is YearCard.Songs -> {
            Heading("Your top songs")
            card.songs.forEachIndexed { index, song -> Ranked(index, song.title, "${song.artist} • ${plural(song.plays, "play")}", song.imageUrl, true) }
        }
        is YearCard.Artists -> {
            Heading("Your top artists")
            card.artists.forEachIndexed { index, artist -> Ranked(index, artist.name, plural(artist.plays, "play"), artist.imageUrl, true) }
        }
        is YearCard.Genres -> {
            Heading("Your top genres")
            card.genres.forEachIndexed { index, genre -> Ranked(index, genre.name, plural(genre.plays, "play"), null, false) }
            if (card.coveragePercent < 100) Text("Based on the ${card.coveragePercent}% of your listening with a known genre.",
                style = MaterialTheme.typography.bodyMedium)
        }
        is YearCard.Habits -> {
            Text("You listened most in", style = MaterialTheme.typography.headlineSmall)
            Text(card.busiestMonth, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
            MonthBars(card.months)
            Text("and usually ${card.busiestHours}", style = MaterialTheme.typography.headlineSmall)
        }
        is YearCard.Discoveries -> {
            Heading("You found ${plural(card.total, "new artist")}")
            Text("First heard since Any Player started saving your history.", style = MaterialTheme.typography.bodyMedium)
            card.months.forEach { month ->
                Column {
                    Text(monthName(month.month), style = MaterialTheme.typography.titleMedium)
                    Text(if (month.count == 1) month.name else "${month.name} and ${count(month.count - 1L)} more", style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        is YearCard.Summary -> Unit
    }
}

@Composable
private fun SummaryCard(card: YearCard.Summary, title: String, modifier: Modifier) {
    Column(modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Heading(title)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SummaryList("Top artists", card.artists, Modifier.weight(1f))
            SummaryList("Top songs", card.songs, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SummaryFact("Minutes", count(card.minutes), Modifier.weight(1f))
            card.genre?.let { SummaryFact("Top genre", it, Modifier.weight(1f)) }
        }
        Text("Any Player", style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun SummaryList(title: String, items: List<String>, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        items.forEachIndexed { index, item ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${index + 1}", style = MaterialTheme.typography.bodyLarge)
                Text(item, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun SummaryFact(title: String, value: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(value, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)

@Composable
private fun Ranked(index: Int, title: String, detail: String, imageUrl: String?, artwork: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("${index + 1}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        if (artwork) Artwork(imageUrl, 56.dp)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun MonthBars(months: List<Long>) {
    val most = months.max().coerceAtLeast(1)
    val color = LocalContentColor.current
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
        months.forEachIndexed { index, listened ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().height((120f * listened / most).coerceAtLeast(2f).dp)
                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(color.copy(alpha = if (listened == most) 1f else 0.5f)))
                Text(Month.of(index + 1).getDisplayName(TextStyle.NARROW_STANDALONE, Locale.getDefault()), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun YearChips(selected: Int, years: List<Int>, onYear: (Int) -> Unit) {
    if ((years + selected).distinct().size < 2) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        years.take(4).forEach { year ->
            FilterChip(year == selected, { if (year != selected) onYear(year) }, label = { Text("$year") },
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary))
        }
    }
}

@Composable
private fun CloseButton(onClose: () -> Unit) = IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Close") }

private fun count(value: Long): String = NumberFormat.getIntegerInstance().format(value)
private fun plural(value: Int, noun: String) = "${count(value.toLong())} $noun${if (value == 1) "" else "s"}"

private suspend fun share(context: Context, image: Bitmap, year: Int) {
    val file = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "share").apply { mkdirs() }
        File(folder, "any-player-$year.png").also { target ->
            target.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
    val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // The chooser reads its preview through the clip's permission grant.
    send.clipData = ClipData.newRawUri(null, uri)
    context.startActivity(Intent.createChooser(send, "Share Your Year"))
}
