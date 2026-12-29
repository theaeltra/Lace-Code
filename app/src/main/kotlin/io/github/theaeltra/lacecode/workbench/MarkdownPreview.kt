package io.github.theaeltra.lacecode.workbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.Block
import io.github.theaeltra.lacecode.agent.RichText
import io.github.theaeltra.lacecode.agent.documentPath
import io.github.theaeltra.lacecode.agent.fitColumns
import io.github.theaeltra.lacecode.agent.headingAt
import io.github.theaeltra.lacecode.agent.readDocument
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.icons.drawSvg
import io.github.theaeltra.lacecode.icons.readSvg
import io.github.theaeltra.lacecode.terminal.TerminalLink
import io.github.theaeltra.lacecode.theme.LaceTheme
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_DOCUMENT = 1024 * 1024
private const val MAX_PICTURE = 20L * 1024 * 1024

/** The longest side of a picture in memory, in pixels. */
private const val MAX_SIDE = 2048

/** Switches a Markdown file between its text and its page. */
@Composable
internal fun PreviewButton(workbench: Workbench) {
    val file = workbench.activeFile ?: return
    if (!workbench.canPreview) return
    IconAction(
        icon = if (file.isRendered) Codicon.Edit else Codicon.Preview,
        label = if (file.isRendered) R.string.show_text else R.string.toggle_preview,
    ) { workbench.togglePreview() }
}

/** The page of a Markdown file. It follows the text, saved or not. */
@Composable
internal fun MarkdownPreview(workbench: Workbench, project: Project, file: OpenFile, modifier: Modifier) {
    val text = file.text ?: return
    var blocks by remember(text) { mutableStateOf<List<Block>?>(null) }
    var isTooLarge by remember(text) { mutableStateOf(false) }
    LaunchedEffect(text) {
        var shown: Long? = null
        while (true) {
            val version = text.version
            val content = if (version == shown) null else text.snapshot()?.bytes
            if (content != null) {
                isTooLarge = content.size > MAX_DOCUMENT
                if (!isTooLarge) blocks = withContext(Dispatchers.Default) { readDocument(content.decodeToString()) }
                shown = version
            }
            delay(500)
        }
    }
    BackHandler(enabled = project.terminals.height == PanelHeight.Closed) { file.isRendered = false }

    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val folder = file.path.parent ?: project.root
    val home = workbench.state.home
    val place = remember(workbench, project, text, folder, home) {
        AgentPlace(
            root = folder,
            home = home,
            open = { link ->
                when (link) {
                    is TerminalLink.Url -> workbench.openLinkOfAgent(link)
                    is TerminalLink.File -> {
                        val path = HostPath(documentPath(link.path, folder, project.root, home))
                        workbench.openFromPage(path, link.line, link.column)
                    }
                }
            },
            refuse = workbench::refuseLink,
            goToHeading = { anchor ->
                val index = headingAt(blocks.orEmpty(), anchor)
                if (index >= 0) scope.launch { list.animateScrollToItem(index) }
            },
        )
    }
    // Code has the color of the editor, so the page has another one.
    Column(modifier.background(LaceTheme.colors["sideBar.background"])) {
        val shown = blocks
        when {
            isTooLarge -> Text(
                text = stringResource(R.string.preview_too_large),
                modifier = Modifier.padding(24.dp),
                color = LaceTheme.colors["descriptionForeground"],
            )
            shown == null -> Loading()
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = list,
                contentPadding = PaddingValues(top = 12.dp, bottom = 64.dp),
            ) {
                items(shown) { block ->
                    when (block) {
                        is Block.Heading -> PageHeading(block, place)
                        is Block.Picture -> {
                            val path = HostPath(documentPath(block.source, folder, project.root, home))
                            PagePicture(workbench, block, path, place)
                        }
                        else -> MessageBlock(block, place)
                    }
                }
            }
        }
    }
}

@Composable
private fun PageHeading(block: Block.Heading, place: AgentPlace) {
    val colors = LaceTheme.colors
    val size = when (block.level) {
        1 -> 24.sp
        2 -> 20.sp
        3 -> 17.sp
        else -> 15.sp
    }
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)) {
        SelectionContainer {
            Text(
                text = styled(block.text, place),
                color = colors["foreground"],
                fontSize = size,
                lineHeight = size * 1.3f,
                fontWeight = FontWeight.Bold,
            )
        }
        if (block.level <= 2) HorizontalDivider(Modifier.padding(top = 6.dp), color = colors["sideBar.border"])
    }
}

/** A picture with the width it has by itself, in dp. */
private class LoadedPicture(val image: ImageBitmap, val width: Float)

@Composable
private fun PagePicture(workbench: Workbench, block: Block.Picture, path: HostPath, place: AgentPlace) {
    val density = LocalDensity.current.density
    val tint = LaceTheme.colors["foreground"].toArgb()
    val isConnected = workbench.isConnected
    val picture by produceState<Result<LoadedPicture>?>(null, path, block.width, density, tint, isConnected) {
        value = try {
            val bytes = workbench.host.files.read(path, MAX_PICTURE).bytes
            Result.success(withContext(Dispatchers.Default) { loadPicture(path.name, bytes, block.width, density, tint) })
        } catch (error: HostException) {
            Result.failure(error)
        } catch (error: IOException) {
            Result.failure(error)
        }
    }
    val padding = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    val link = block.link
    val shown = (picture ?: return).getOrNull()
    if (shown == null) {
        Text(
            text = visible(block.name.ifBlank { block.source }),
            modifier = padding,
            color = LaceTheme.colors["descriptionForeground"],
        )
        return
    }
    val width = block.width?.toFloat() ?: shown.width
    Image(
        bitmap = shown.image,
        contentDescription = block.name.ifBlank { null },
        modifier = padding
            .widthIn(max = width.coerceAtLeast(1f).dp)
            .fillMaxWidth()
            .aspectRatio(shown.image.width.toFloat() / shown.image.height)
            .then(if (link == null) Modifier else Modifier.clickable(role = Role.Button) { place.follow(link) }),
    )
}

private fun loadPicture(name: String, bytes: ByteArray, wanted: Int?, density: Float, tint: Int): LoadedPicture {
    if (name.endsWith(".svg", ignoreCase = true)) {
        val svg = readSvg(bytes.decodeToString())
        val box = svg.box
        val own = svg.root["width"]?.removeSuffix("px")?.toFloatOrNull()?.takeIf { it > 0 } ?: box.width
        val width = wanted?.toFloat() ?: own
        // It is drawn into a square and cut to its own shape.
        val longest = max(box.width, box.height)
        val side = (width * longest / box.width * density).coerceIn(1f, MAX_SIDE.toFloat())
        val square = drawSvg(svg, side.roundToInt(), tint)
        val cutWidth = (square.width * box.width / longest).roundToInt().coerceIn(1, square.width)
        val cutHeight = (square.height * box.height / longest).roundToInt().coerceIn(1, square.height)
        val left = (square.width - cutWidth) / 2
        val top = (square.height - cutHeight) / 2
        return LoadedPicture(Bitmap.createBitmap(square, left, top, cutWidth, cutHeight).asImageBitmap(), own)
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val width = options.outWidth
    if (width <= 0 || options.outHeight <= 0) throw IOException("not a picture")
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (max(width, options.outHeight) / options.inSampleSize > MAX_SIDE) options.inSampleSize *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("not a picture")
    return LoadedPicture(bitmap.asImageBitmap(), width.toFloat())
}

/** A table whose cells are wrapped. It scrolls sideways when its columns would become too narrow. */
@Composable
internal fun GridTable(block: Block.Grid, place: AgentPlace) {
    val colors = LaceTheme.colors
    val rows = if (block.header.isEmpty()) block.rows else listOf(block.header) + block.rows
    val natural = remember(block) {
        List(rows.maxOfOrNull { it.size } ?: 0) { column ->
            val longest = rows.maxOf { row -> row.getOrNull(column)?.text?.lineSequence()?.maxOf { it.length } ?: 0 }
            (longest * 8f + 16f).coerceIn(48f, 480f)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val widths = fitColumns(natural, room = maxWidth.value, least = 120f)
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            rows.forEachIndexed { index, row ->
                GridRow(row, widths, isHeader = index == 0 && block.header.isNotEmpty(), place)
                HorizontalDivider(Modifier.width(widths.sum().dp), color = colors["sideBar.border"])
            }
        }
    }
}

@Composable
private fun GridRow(row: List<RichText>, widths: List<Float>, isHeader: Boolean, place: AgentPlace) {
    Row(Modifier.padding(vertical = 6.dp), Arrangement.Start, Alignment.Top) {
        widths.forEachIndexed { column, width ->
            Text(
                text = styled(row.getOrNull(column) ?: RichText(""), place),
                modifier = Modifier.width(width.dp).padding(end = 12.dp),
                color = LaceTheme.colors["foreground"],
                fontWeight = if (isHeader) FontWeight.Bold else null,
            )
        }
    }
}
