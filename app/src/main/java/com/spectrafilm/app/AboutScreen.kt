/*
 * Spektrafilm for Android — About screen (3-card Smoked Liquid Glass layout). GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Brand header card, Thanks card (6 chips), and consolidated Open-source & license card
 * (preserving GPL-3.0-only, LGPL-2.1-only, and mandatory upstream attribution notices +
 * offline legal documents viewer).
 */
package com.spectrafilm.app

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal const val PROJECT_GPL_ASSET = "legal/spektrafilm/LICENSE.GPL-3.0"
internal const val PROJECT_NOTICE_ASSET = "legal/spektrafilm/NOTICE.md"
internal const val LIBRAW_DISTRIBUTION_ROUTE = "LGPL-2.1-only"
internal const val LIBRAW_ROUTE_STATUS =
    "LibRaw Android distribution route: LGPL-2.1-only."
private const val LIBRAW_COPYRIGHT_ASSET = "third_party/libraw/COPYRIGHT"
private const val LIBRAW_LGPL_ASSET = "third_party/libraw/LICENSE.LGPL"
private const val LIBRAW_CDDL_ASSET = "third_party/libraw/LICENSE.CDDL"

internal const val LIBRAW_LICENSE_STATUS =
    "LibRaw 0.22.2 is offered upstream under a choice of the GNU Lesser General Public " +
        "License version 2.1 or the Common Development and Distribution License version 1.0. " +
        "Spektrafilm Android distributes it under the GNU Lesser General Public License " +
        "version 2.1 only. Both upstream license texts are bundled for provenance."

private data class LegalDocument(
    @StringRes val titleRes: Int,
    val assetPath: String,
)

private val bundledLegalDocuments = listOf(
    LegalDocument(R.string.screen_about_doc_app_gpl, PROJECT_GPL_ASSET),
    LegalDocument(R.string.screen_about_doc_app_notices, PROJECT_NOTICE_ASSET),
    LegalDocument(R.string.screen_about_doc_libraw_copyright, LIBRAW_COPYRIGHT_ASSET),
    LegalDocument(R.string.screen_about_doc_libraw_lgpl, LIBRAW_LGPL_ASSET),
    LegalDocument(R.string.screen_about_doc_libraw_cddl, LIBRAW_CDDL_ASSET),
)

/** Full-screen About, sharing the Smoked Liquid Glass card system with Settings. */
@Composable
fun AboutScreen(
    @Suppress("UNUSED_PARAMETER") onOpenHowTo: (() -> Unit)? = null,
) {
    val scaffoldHost = LocalVoraGlassScaffoldHost.current
    val scrollState = scaffoldHost?.scrollState ?: rememberScrollState()
    val outerPadding = scaffoldHost?.contentPadding ?: PaddingValues(top = 8.dp, bottom = 24.dp)

    ProvideVoraDarkGlassContentTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(VoraSettingsGlassTokens.ScreenBackground)
                .verticalScroll(scrollState)
                .padding(outerPadding)
                .padding(horizontal = VoraSettingsGlassTokens.PageHorizontalPadding),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            AboutContent()
        }
    }
}

/**
 * Streamlined 3-card About layout (16dp horizontal margin, 16dp vertical gap between cards):
 * 1. Brand header card (Vora + version · by Grayson Lin + tagline)
 * 2. Thanks card (acknowledgement copy + 6 glass link chips)
 * 3. Open-source & license card (GPL-3.0-only, LGPL-2.1-only, mandatory attribution,
 *    offline legal notices, and compact source code link)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboutContent() {
    val ctx = LocalContext.current
    var showOpenSourceNotices by remember { mutableStateOf(false) }

    if (showOpenSourceNotices) {
        OpenSourceNoticesDialog(onDismiss = { showOpenSourceNotices = false })
    }

    // --- Card 1: Brand header card ---
    VoraGlassCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
        ) {
            Text(
                text = stringResource(R.string.app_name),
                fontSize = 24.sp,
                lineHeight = 30.sp,
                fontWeight = FontWeight.SemiBold,
                color = VoraSettingsGlassTokens.TitleColor,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(
                    R.string.screen_about_version_author,
                    appVersionName(ctx),
                    appVersionCode(ctx),
                ),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = VoraSettingsGlassTokens.SubtitleColor,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.screen_about_tagline),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = VoraSettingsGlassTokens.BodyColor,
            )
        }
    }

    // --- Card 2: Thanks card ---
    VoraGlassCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.screen_about_thanks_heading),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp,
                color = VoraSettingsGlassTokens.AccentAmber,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.screen_about_thanks_body),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = VoraSettingsGlassTokens.BodyColor,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 2.dp),
            ) {
                VoraGlassLinkChip(stringResource(R.string.screen_link_akshay), Links.SOURCE)
                VoraGlassLinkChip(stringResource(R.string.screen_link_spektrafilm), Links.SPEKTRAFILM)
                VoraGlassLinkChip(stringResource(R.string.screen_link_haze), Links.HAZE)
                VoraGlassLinkChip(stringResource(R.string.screen_link_colour_science), Links.COLOUR_SCIENCE)
                VoraGlassLinkChip(stringResource(R.string.screen_link_libraw), Links.LIBRAW)
                VoraGlassLinkChip(stringResource(R.string.screen_link_pixls), Links.PIXLS)
            }
        }
    }

    // --- Card 3: Consolidated Open-source & license card ---
    VoraGlassCard {
        // Section A: GPL-3.0-only & LibRaw LGPL-2.1-only route
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.screen_about_open_source_license_heading),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp,
                color = VoraSettingsGlassTokens.AccentAmber,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.screen_about_license_body),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = VoraSettingsGlassTokens.BodyColor,
            )
            Text(
                text = stringResource(R.string.screen_about_libraw_route_note, LIBRAW_ROUTE_STATUS),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = VoraSettingsGlassTokens.SubtitleColor,
            )
        }

        VoraGlassHairlineDivider(startIndent = 18.dp, endIndent = 18.dp)

        // Section B: GPLv3 section 7(b) mandatory attribution & reuse terms (verbatim selectable)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.screen_about_reuse_heading),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = VoraSettingsGlassTokens.TitleColor,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.screen_about_reuse_body),
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = VoraSettingsGlassTokens.BodyMutedColor,
            )
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(SpektraBrand.settingsGlassNoticeWellBg)
                        .border(0.5.dp, SpektraBrand.settingsGlassNoticeWellBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.screen_about_reuse_notice_app),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = VoraSettingsGlassTokens.NoticeTextColor,
                    )
                    Text(
                        text = stringResource(R.string.screen_about_reuse_notice_engine),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = VoraSettingsGlassTokens.NoticeTextColor,
                    )
                }
            }
            Text(
                text = stringResource(R.string.screen_about_reuse_both),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = VoraSettingsGlassTokens.SubtitleColor,
            )

            // Compact actions: View source code + Open-source notices + Releases + GPLv3
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                VoraGlassLinkChip(
                    label = stringResource(R.string.screen_about_view_source_code),
                    url = Links.SOURCE,
                    accent = true,
                    showExternalIcon = true,
                )
                VoraGlassActionChip(
                    label = stringResource(R.string.screen_about_open_source_notices),
                    onClick = { showOpenSourceNotices = true },
                )
                VoraGlassLinkChip(stringResource(R.string.screen_link_releases), Links.RELEASES)
                VoraGlassLinkChip(stringResource(R.string.screen_link_gplv3), Links.GPLV3)
            }
        }
    }
}

@Composable
private fun VoraGlassActionChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .heightIn(min = 32.dp)
            .clip(CircleShape)
            .background(SpektraBrand.settingsGlassChipBg, CircleShape)
            .border(0.75.dp, VoraSettingsGlassTokens.CapsuleRimBrush, CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SpektraBrand.settingsGlassRippleStrong),
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            color = VoraSettingsGlassTokens.BodyColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OpenSourceNoticesDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var selectedDocument by remember { mutableStateOf(bundledLegalDocuments.first()) }
    val documentText = remember(ctx, selectedDocument.assetPath) {
        readBundledLegalText(ctx, selectedDocument.assetPath)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        ProvideVoraDarkGlassContentTheme {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = VoraSettingsGlassTokens.ScreenBackground,
                contentColor = VoraSettingsGlassTokens.TitleColor,
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    @OptIn(ExperimentalMaterial3Api::class)
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = VoraSettingsGlassTokens.ScreenBackground,
                            titleContentColor = VoraSettingsGlassTokens.TitleColor,
                            navigationIconContentColor = VoraSettingsGlassTokens.TitleColor,
                        ),
                        title = {
                            Text(
                                stringResource(R.string.screen_about_open_source_notices),
                                modifier = Modifier.semantics { heading() },
                            )
                        },
                        navigationIcon = {
                            IconButton(onClick = onDismiss) {
                                Icon(
                                    SpectraIcons.Cancel,
                                    contentDescription = stringResource(R.string.screen_close),
                                )
                            }
                        },
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            stringResource(R.string.screen_about_notices_app_heading),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            stringResource(R.string.screen_about_notices_app_body),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.screen_about_notices_libraw_heading),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            stringResource(R.string.screen_about_notices_libraw_body),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            LIBRAW_LICENSE_STATUS,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            LIBRAW_ROUTE_STATUS,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            VoraGlassLinkChip(stringResource(R.string.screen_link_libraw_source), Links.LIBRAW_SOURCE)
                            VoraGlassLinkChip(
                                stringResource(R.string.screen_link_libraw_archive),
                                Links.LIBRAW_0222_ARCHIVE,
                            )
                            VoraGlassLinkChip(stringResource(R.string.screen_link_app_source), Links.SOURCE)
                            VoraGlassLinkChip(stringResource(R.string.screen_link_release_materials), Links.RELEASES)
                        }
                        Text(
                            stringResource(R.string.screen_about_bundled_docs_heading),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.semantics { heading() },
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            bundledLegalDocuments.forEach { document ->
                                FilterChip(
                                    selected = selectedDocument == document,
                                    onClick = { selectedDocument = document },
                                    label = { Text(stringResource(document.titleRes)) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.22f),
                                        selectedLabelColor = VoraSettingsGlassTokens.AccentAmber,
                                    ),
                                    modifier = Modifier.semantics { role = Role.RadioButton },
                                )
                            }
                        }
                        HorizontalDivider(color = VoraSettingsGlassTokens.DividerColor)
                        Text(
                            stringResource(selectedDocument.titleRes),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.semantics { heading() },
                        )
                        SelectionContainer {
                            Text(
                                documentText,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun readBundledLegalText(context: Context, assetPath: String): String =
    runCatching {
        context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrElse {
        context.getString(R.string.screen_about_legal_text_unavailable, Links.SOURCE)
    }
