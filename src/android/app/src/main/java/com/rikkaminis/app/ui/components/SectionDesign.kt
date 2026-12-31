package com.rikkaminis.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Shared spacing and surfaces for settings cards, form fields and lists. */
object SectionDesign {
    val ScreenHorizontalPadding = 16.dp
    val CardShape = RoundedCornerShape(20.dp)
    val FirstSectionTopGap = 16.dp
    val SectionTopGap = 24.dp
    val HeaderToCardGap = 8.dp
    val CardToFooterGap = 8.dp
    val InterRowGap = 8.dp
    val RowMinHeight = 48.dp
    val TextFieldMinHeight = 56.dp
    val RowHorizontalPadding = 16.dp
    val RowVerticalPadding = 10.dp
    val CardInnerVerticalPadding = 4.dp
    val DividerThickness = 1.dp
    val DividerStartInset = 16.dp

    @Composable
    @ReadOnlyComposable
    fun cardColor(): Color = MaterialTheme.colorScheme.surfaceContainerLow

    @Composable
    @ReadOnlyComposable
    fun screenBackgroundColor(): Color = MaterialTheme.colorScheme.background

    @Composable
    @ReadOnlyComposable
    fun dividerColor(): Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)

    @Composable
    @ReadOnlyComposable
    fun footerColor(): Color = MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(
            start = SectionDesign.ScreenHorizontalPadding + 8.dp,
            end = SectionDesign.ScreenHorizontalPadding + 8.dp,
            bottom = SectionDesign.HeaderToCardGap,
        ),
    )
}

/**
 * Footer caption below a card.
 */
@Composable
fun SectionFooter(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = SectionDesign.footerColor(),
        modifier = modifier.padding(
            start = SectionDesign.ScreenHorizontalPadding + 8.dp,
            end = SectionDesign.ScreenHorizontalPadding + 8.dp,
            top = SectionDesign.CardToFooterGap,
        ),
    )
}

/**
 * Container for one or more rows in a settings section. Replaces ad-hoc
 * Surface call sites that
 * each pick their own color / shape / padding. Pass child rows; they get
 * the card background + corner clipping and divide themselves with
 * [SectionDivider] when stacked.
 */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = SectionDesign.cardColor(),
        shape = SectionDesign.CardShape,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SectionDesign.ScreenHorizontalPadding),
    ) {
        Column(
            modifier = Modifier.padding(vertical = SectionDesign.CardInnerVerticalPadding),
            content = content,
        )
    }
}

/** Divider between rows inside a [SectionCard]. */
@Composable
fun SectionDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(start = SectionDesign.DividerStartInset),
        thickness = SectionDesign.DividerThickness,
        color = SectionDesign.dividerColor(),
    )
}

/**
 * Inline label placed directly above a [SectionTextField] (or
 * [SectionDropdown]) when several labelled fields share a section but
 * each row needs its own short caption — too small a scope for a full
 * [SectionHeader]. Used by ModelEntryDetail / AddCustomModel /
 * AddProvider for fields like "Model ID" / "Display Name" / "Context Window".
 *
 * The previous `label =` slot on [SectionTextField] used Material3's
 * floating-label DecorationBox, but the row's tight `RowVerticalPadding`
 * (10dp) leaves no headroom — input glyphs overlap the floating label.
 * iOS Form puts every label outside its cell, so we follow the same
 * pattern: render the caption with this composable, then drop the
 * field below it.
 *
 * Horizontal padding is 0: callsites place this inside [SettingsCardBlock]
 * (or a manually padded Column) which already adds the 16dp inset. Adding
 * our own 16dp on top would double-indent the label relative to sibling
 * SectionHeader / description text / radio rows — see T353. Mirrors
 * SectionTextField's contentPadding=0 from T352.
 */
@Composable
fun RowLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(bottom = 6.dp),
    )
}
