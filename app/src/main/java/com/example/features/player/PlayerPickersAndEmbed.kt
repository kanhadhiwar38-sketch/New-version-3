package com.example.features.player

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.example.core.extractor.cloudstream.SourceNormalizer
import com.example.core.models.VideoSource
import com.example.core.theme.AppColors
import com.example.core.theme.AppText

internal data class VideoQualityOption(
    val id: String,
    val label: String,
    val height: Int? = null,
    val groupIndex: Int? = null,
    val trackIndex: Int? = null,
    val variantSource: VideoSource? = null,
)

internal data class SubtitleOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val groupIndex: Int? = null,
    val trackIndex: Int? = null,
)

@OptIn(UnstableApi::class)
internal fun extractPlayerQualityOptions(
    player: ExoPlayer,
    variantSources: List<VideoSource>,
): List<VideoQualityOption> {
    val out = ArrayList<VideoQualityOption>()
    val autoSource = variantSources.firstOrNull {
        it.quality.equals("Auto", ignoreCase = true)
    }
    out.add(VideoQualityOption(id = "auto", label = "Auto", variantSource = autoSource))

    val seenHeights = HashSet<Int>()
    val groups = player.currentTracks.groups
    for (gIdx in groups.indices) {
        val group = groups[gIdx]
        if (group.type != C.TRACK_TYPE_VIDEO) continue
        for (tIdx in 0 until group.length) {
            if (!group.isTrackSupported(tIdx)) continue
            val fmt = group.getTrackFormat(tIdx)
            val h = normalizeHeightTier(fmt.width, fmt.height)
            if (h > 0 && seenHeights.add(h)) {
                out.add(
                    VideoQualityOption(
                        id = "track:$h",
                        label = "${h}p",
                        height = h,
                        groupIndex = gIdx,
                        trackIndex = tIdx,
                    ),
                )
            }
        }
    }

    for (variant in variantSources) {
        val h = SourceNormalizer.parseQualityInt(variant.quality ?: variant.label) ?: continue
        if (seenHeights.add(h)) {
            out.add(
                VideoQualityOption(
                    id = "variant:$h",
                    label = "${h}p",
                    height = h,
                    variantSource = variant,
                ),
            )
        }
    }

    val auto = out.first()
    val sorted = out.drop(1).sortedByDescending { it.height ?: 0 }
    return listOf(auto) + sorted
}

private fun normalizeHeightTier(width: Int, height: Int): Int {
    if (height <= 0 && width <= 0) return 0
    return when {
        width >= 3600 || height >= 2000 -> 2160
        width >= 2400 || height >= 1350 -> 1440
        width >= 1700 || height >= 960 -> 1080
        width >= 1150 || height >= 660 -> 720
        width >= 760 || height >= 430 -> 480
        height > 0 -> height
        else -> 0
    }
}

@OptIn(UnstableApi::class)
internal fun applyQualitySelection(
    player: ExoPlayer,
    option: VideoQualityOption,
    activeSource: VideoSource,
    onSwitchVariant: (VideoSource, Long) -> Unit,
) {
    val variant = option.variantSource
    if (variant != null && variant.url != activeSource.url) {
        onSwitchVariant(variant, player.currentPosition.coerceAtLeast(0L))
        return
    }

    val builder = player.trackSelectionParameters.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)

    if (option.groupIndex != null && option.trackIndex != null) {
        val group = player.currentTracks.groups.getOrNull(option.groupIndex)
        if (group != null) {
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, option.trackIndex))
        }
    } else if (option.height != null) {
        builder.setMaxVideoSize(Int.MAX_VALUE, option.height)
    } else {
        builder.clearVideoSizeConstraints()
    }
    player.trackSelectionParameters = builder.build()
}

@OptIn(UnstableApi::class)
internal fun extractPlayerSubtitleOptions(player: ExoPlayer): List<SubtitleOption> {
    val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
    val trackOptions = ArrayList<SubtitleOption>()
    var anySelected = false

    val groups = player.currentTracks.groups
    for (gIdx in groups.indices) {
        val group = groups[gIdx]
        if (group.type != C.TRACK_TYPE_TEXT) continue
        for (tIdx in 0 until group.length) {
            val fmt = group.getTrackFormat(tIdx)
            val label = fmt.label?.takeIf { it.isNotBlank() }
                ?: fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase()
                ?: "Subtitle ${trackOptions.size + 1}"
            val isSelected = !textDisabled && group.isTrackSelected(tIdx)
            if (isSelected) anySelected = true
            trackOptions.add(
                SubtitleOption(
                    id = "sub:$gIdx:$tIdx",
                    label = label,
                    selected = isSelected,
                    groupIndex = gIdx,
                    trackIndex = tIdx,
                ),
            )
        }
    }

    val offOption = SubtitleOption(
        id = "sub:off",
        label = "Off",
        selected = !anySelected || textDisabled,
    )
    return listOf(offOption) + trackOptions
}

@OptIn(UnstableApi::class)
internal fun applySubtitleSelection(player: ExoPlayer, option: SubtitleOption) {
    val builder = player.trackSelectionParameters.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)

    if (option.groupIndex == null || option.trackIndex == null) {
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
    } else {
        val group = player.currentTracks.groups.getOrNull(option.groupIndex)
        if (group != null) {
            builder
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .addOverride(TrackSelectionOverride(group.mediaTrackGroup, option.trackIndex))
        }
    }
    player.trackSelectionParameters = builder.build()
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QualityPickerSheet(
    options: List<VideoQualityOption>,
    selectedLabel: String,
    onSelect: (VideoQualityOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = AppColors.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(AppColors.hairline),
            )
            Text(
                text = "Video quality",
                style = AppText.headline,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            )
            LazyColumn {
                items(options, key = { it.id }) { option ->
                    val isSelected = option.label.equals(selectedLabel, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable { onSelect(option) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = option.label,
                            style = AppText.body.copy(
                                color = if (isSelected) AppColors.accent else AppColors.textPrimary,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected",
                                tint = AppColors.accent,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubtitlePickerSheet(
    options: List<SubtitleOption>,
    onSelect: (SubtitleOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = AppColors.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(AppColors.hairline),
            )
            Text(
                text = "Subtitles",
                style = AppText.headline,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            )
            LazyColumn {
                items(options, key = { it.id }) { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable { onSelect(option) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = option.label,
                            style = AppText.body.copy(
                                color = if (option.selected) AppColors.accent else AppColors.textPrimary,
                                fontWeight = if (option.selected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        if (option.selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected",
                                tint = AppColors.accent,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
