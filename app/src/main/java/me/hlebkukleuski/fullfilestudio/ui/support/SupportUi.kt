/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

package me.hlebkukleuski.fullfilestudio.ui.support

import me.hlebkukleuski.fullfilestudio.support.SponsorNames
import me.hlebkukleuski.fullfilestudio.support.SponsorSubmitResult
import me.hlebkukleuski.fullfilestudio.support.SponsorWallChannel
import me.hlebkukleuski.fullfilestudio.ui.theme.RatedSupporterSettingsColor
import me.hlebkukleuski.fullfilestudio.ui.components.AdaptiveButtonLabel
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Immutable
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.launch
import me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository
import me.hlebkukleuski.fullfilestudio.support.AppSupportGateway
import me.hlebkukleuski.fullfilestudio.support.DonationChannel
import me.hlebkukleuski.fullfilestudio.support.DonationError
import me.hlebkukleuski.fullfilestudio.support.DonationOption
import me.hlebkukleuski.fullfilestudio.support.DonationOptionKind
import me.hlebkukleuski.fullfilestudio.support.SupportFailure
import me.hlebkukleuski.fullfilestudio.support.RatingSubmitResult
import me.hlebkukleuski.fullfilestudio.ui.i18n.AppStrings
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.DonorSupporterSettingsColor
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

private val StarGold = Color(0xFFFFC107)
private val SUPPORT_BUTTON_HEIGHT = 52.dp
private val RATE_CARD_HEIGHT = 86.dp

@Immutable
data class SupportButtonStyle(
    val container: Color,
    val content: Color,
    val border: Color,
    val emptyStar: Color
)

const val ELITE_HAT_EMOJI = "\uD83C\uDFA9"

@Composable
fun rememberRateButtonStyle(colored: Boolean): SupportButtonStyle {
    val palette = LocalAppPalette.current
    return if (colored) {
        SupportButtonStyle(RatedSupporterSettingsColor, Color.White, RatedSupporterSettingsColor, Color.White.copy(alpha = 0.75f))
    } else {
        SupportButtonStyle(Color.Transparent, palette.primaryText, palette.border, palette.secondaryText)
    }
}

@Composable
fun rememberDonateButtonStyle(colored: Boolean): SupportButtonStyle {
    val palette = LocalAppPalette.current
    return if (colored) {
        SupportButtonStyle(DonorSupporterSettingsColor, Color.Black, DonorSupporterSettingsColor, Color.Black.copy(alpha = 0.6f))
    } else {
        SupportButtonStyle(Color.Transparent, palette.primaryText, palette.border, palette.secondaryText)
    }
}

@Composable
fun RatingStarsRow(
    selectedStars: Int,
    onStarSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    starSize: Dp = 28.dp,
    enabled: Boolean = true,
    emptyStarColor: Color = LocalAppPalette.current.secondaryText
) {
    val strings = LocalAppStrings.current
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        for (star in 1..5) {
            val filled = star <= selectedStars
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(enabled = enabled, role = Role.Button) { onStarSelected(star) }
                    .semantics { contentDescription = strings.starContentDescription(star) },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (filled) AppIcons.Star else AppIcons.StarOutline,
                    contentDescription = null,
                    tint = if (filled) StarGold else emptyStarColor,
                    modifier = Modifier.size(starSize)
                )
            }
        }
    }
}

internal fun ratingFailureMessage(strings: AppStrings, failure: SupportFailure): String = when (failure) {
    SupportFailure.NETWORK -> strings.ratingNetworkError
    SupportFailure.REJECTED -> strings.ratingRejectedError
    SupportFailure.NOT_CONFIGURED, SupportFailure.UNAVAILABLE -> strings.ratingUnavailableError
}

internal fun sponsorFailureMessage(strings: AppStrings, failure: SupportFailure): String = when (failure) {
    SupportFailure.NETWORK -> strings.sponsorNetworkError
    SupportFailure.REJECTED -> strings.sponsorRejectedError
    SupportFailure.NOT_CONFIGURED, SupportFailure.UNAVAILABLE -> strings.sponsorUnavailableError
}

internal fun donationErrorMessage(strings: AppStrings, error: DonationError): String = when (error) {
    DonationError.NO_HANDLER_APP -> strings.donateNoHandlerApp
}

private fun reportRatingResult(context: Context, strings: AppStrings, result: RatingSubmitResult) {
    val message = when (result) {
        RatingSubmitResult.Submitted -> strings.ratingThanksMessage
        RatingSubmitResult.HandedOffToStore -> strings.ratingStoreHandoffMessage
        is RatingSubmitResult.Failed -> ratingFailureMessage(strings, result.reason)
    }
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

@Composable
fun DrawerSupportSection(
    gateway: AppSupportGateway,
    supportState: SupportStateRepository
) {
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val ratingStars by supportState.ratingStars.collectAsState()
    val hasDonated by supportState.hasDonated.collectAsState()
    val colored by supportState.supportButtonsColored.collectAsState()
    val donationsEnabled = gateway.donationChannel != DonationChannel.NONE
    val rateStyle = rememberRateButtonStyle(colored)
    val donateStyle = rememberDonateButtonStyle(colored)
    var showDonationDialog by remember { mutableStateOf(false) }
    var showRatingDialog by remember { mutableStateOf(false) }
    var isSubmittingInline by remember { mutableStateOf(false) }
    var pendingInlineStars by remember { mutableIntStateOf(0) }

    if (donationsEnabled && showDonationDialog) {
        DonationDialog(gateway = gateway, supportState = supportState, onDismiss = { showDonationDialog = false })
    }
    if (showRatingDialog && activity != null) {
        RatingDialog(
            gateway = gateway,
            activity = activity,
            initialStars = ratingStars,
            colored = colored,
            onDismiss = { showRatingDialog = false }
        )
    }

    if (donationsEnabled) {
        SupportActionButton(
            style = donateStyle,
            onClick = { showDonationDialog = true }
        ) {
            AdaptiveButtonLabel(
                text = if (hasDonated) strings.donateSupporterStatus else strings.donateButton,
                color = donateStyle.content,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(6.dp))
            Text(ELITE_HAT_EMOJI, fontSize = 18.sp)
        }
        Spacer(Modifier.height(10.dp))
    } else {
        val palette = LocalAppPalette.current
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp),
            shape = RoundedCornerShape(12.dp),
            color = palette.surfaceElevated,
            border = BorderStroke(1.dp, palette.border)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = strings.moreInfoWebsiteNotice,
                    color = palette.secondaryText,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }

    if (ratingStars == 0) {
        Surface(
            modifier = Modifier.fillMaxWidth().height(RATE_CARD_HEIGHT),
            shape = RoundedCornerShape(12.dp),
            color = rateStyle.container,
            border = BorderStroke(1.dp, rateStyle.border)
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                AdaptiveButtonLabel(
                    text = strings.rateAppButton,
                    color = rateStyle.content,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth()
                )
                Box(modifier = Modifier.height(42.dp), contentAlignment = Alignment.Center) {
                    if (isSubmittingInline) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = rateStyle.content)
                    } else {
                        RatingStarsRow(
                            selectedStars = pendingInlineStars,
                            enabled = activity != null,
                            emptyStarColor = rateStyle.emptyStar,
                            onStarSelected = { stars ->
                                val host = activity ?: return@RatingStarsRow
                                pendingInlineStars = stars
                                isSubmittingInline = true
                                scope.launch {
                                    val result = try {
                                        gateway.submitRating(host, stars, isChange = false)
                                    } finally {
                                        isSubmittingInline = false
                                    }
                                    if (result is RatingSubmitResult.Failed) pendingInlineStars = 0
                                    reportRatingResult(context, strings, result)
                                }
                            }
                        )
                    }
                }
            }
        }
    } else {
        SupportActionButton(
            style = rateStyle,
            onClick = { showRatingDialog = true }
        ) {
            AdaptiveButtonLabel(
                text = strings.changeRatingButton,
                color = rateStyle.content,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(8.dp))
            for (star in 1..5) {
                Icon(
                    imageVector = if (star <= ratingStars) AppIcons.Star else AppIcons.StarOutline,
                    contentDescription = null,
                    tint = if (star <= ratingStars) StarGold else rateStyle.emptyStar,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
fun SupportActionButton(
    style: SupportButtonStyle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(SUPPORT_BUTTON_HEIGHT),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        border = BorderStroke(1.dp, style.border),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = style.container, contentColor = style.content),
        content = content
    )
}

@Composable
fun SupportColorsToggleRow(supportState: SupportStateRepository) {
    val colored by supportState.supportButtonsColored.collectAsState()
    SupportColorsToggleRow(colored = colored, onToggle = { supportState.setSupportButtonsColored(it) })
}

@Composable
private fun SupportColorsToggleRow(colored: Boolean, onToggle: (Boolean) -> Unit) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .toggleable(value = colored, role = Role.Switch, onValueChange = onToggle)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AdaptiveButtonLabel(
            text = strings.supportButtonsColoredToggle,
            color = palette.secondaryText,
            maxFontSize = 13.sp,
            textAlign = TextAlign.Start,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = colored,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = palette.accent,
                checkedBorderColor = palette.accent,
                uncheckedThumbColor = palette.primaryText,
                uncheckedTrackColor = palette.surfaceElevated,
                uncheckedBorderColor = palette.primaryText
            )
        )
    }
}

@Composable
fun RatingDialog(
    gateway: AppSupportGateway,
    activity: Activity,
    initialStars: Int,
    colored: Boolean,
    onDismiss: () -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val style = rememberRateButtonStyle(colored)
    val container = if (colored) style.container else palette.surface
    val primary = if (colored) style.content else palette.primaryText
    val secondary = if (colored) style.content.copy(alpha = 0.82f) else palette.secondaryText
    var selected by remember { mutableIntStateOf(initialStars.coerceIn(0, 5)) }
    var isSubmitting by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Dialog(onDismissRequest = { if (!isSubmitting) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = container,
            border = BorderStroke(1.dp, if (colored) style.border else palette.border)
        ) {
            Column(modifier = Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(strings.ratingDialogTitle, color = primary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(strings.ratingDialogSubtitle, color = secondary, fontSize = 13.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                RatingStarsRow(
                    selectedStars = selected,
                    onStarSelected = { selected = it; errorText = null },
                    starSize = 34.dp,
                    enabled = !isSubmitting,
                    emptyStarColor = style.emptyStar
                )
                errorText?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, color = if (colored) Color.White else palette.errorBadge, fontSize = 13.sp, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(16.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isSubmitting,
                        modifier = Modifier.weight(1f).height(SUPPORT_BUTTON_HEIGHT)
                    ) {
                        AdaptiveButtonLabel(strings.cancelBtn, color = primary)
                    }
                    Button(
                        onClick = {
                            val stars = selected
                            isSubmitting = true
                            errorText = null
                            scope.launch {
                                val result = try {
                                    gateway.submitRating(activity, stars, isChange = true)
                                } finally {
                                    isSubmitting = false
                                }
                                if (result is RatingSubmitResult.Failed) {
                                    errorText = ratingFailureMessage(strings, result.reason)
                                } else {
                                    reportRatingResult(context, strings, result)
                                    onDismiss()
                                }
                            }
                        },
                        enabled = selected in 1..5 && !isSubmitting,
                        shape = RoundedCornerShape(10.dp),
                        colors = if (colored) {
                            ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = RatedSupporterSettingsColor)
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f).height(SUPPORT_BUTTON_HEIGHT)
                    ) {
                        if (isSubmitting) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            AdaptiveButtonLabel(
                                strings.ratingSubmitButton,
                                color = if (colored) RatedSupporterSettingsColor else LocalContentColor.current,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DonationDialog(
    gateway: AppSupportGateway,
    supportState: SupportStateRepository,
    onDismiss: () -> Unit
) {
    if (gateway.donationChannel == DonationChannel.NONE) return
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val state by gateway.donationState.collectAsState()
    val hasDonated by supportState.hasDonated.collectAsState()
    val colored by supportState.supportButtonsColored.collectAsState()
    val donateStyle = rememberDonateButtonStyle(colored)
    val optionContainer = if (colored) DonorSupporterSettingsColor else palette.accent
    val optionContent = if (colored) Color.Black else if (palette.isDark) Color.Black else Color.White
    val clipboard = remember(context) { context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }

    LaunchedEffect(gateway) { gateway.refreshDonationOptions() }

    Dialog(onDismissRequest = {
        gateway.clearDonationError()
        onDismiss()
    }) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = palette.surface,
            border = BorderStroke(if (colored) 2.dp else 1.dp, if (colored) donateStyle.border else palette.border)
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AdaptiveButtonLabel(
                        text = strings.donateDialogTitle,
                        color = palette.primaryText,
                        maxFontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(8.dp))
                    EliteHatBadge()
                }
                Spacer(Modifier.height(10.dp))
                Text(strings.donateDialogBody, color = palette.secondaryText, fontSize = 13.sp, lineHeight = 18.sp)

                if (hasDonated) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = strings.donateThanksMessage,
                        color = palette.primaryText,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(DonorSupporterSettingsColor.copy(alpha = 0.18f))
                            .border(1.dp, DonorSupporterSettingsColor, RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    )
                }
                Spacer(Modifier.height(14.dp))

                val linkOptions = state.options.filter { it.kind != DonationOptionKind.CRYPTO_WALLET }
                val walletOptions = state.options.filter { it.kind == DonationOptionKind.CRYPTO_WALLET }

                linkOptions.forEach { option ->
                    DonationOptionButton(
                        option = option,
                        container = optionContainer,
                        content = optionContent,
                        enabled = activity != null,
                        onClick = { activity?.let { gateway.launchDonation(it, option) } }
                    )
                    Spacer(Modifier.height(8.dp))
                }

                if (walletOptions.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(strings.donateCryptoSectionTitle, color = palette.secondaryText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    walletOptions.forEach { option ->
                        CryptoWalletCard(
                            option = option,
                            onCopy = {
                                clipboard?.setPrimaryClip(ClipData.newPlainText(option.label, option.detail))
                                Toast.makeText(context, strings.donateAddressCopiedMessage, Toast.LENGTH_SHORT).show()
                            },
                            onOpenWallet = { activity?.let { gateway.launchDonation(it, option) } }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }

                state.error?.let { error ->
                    Spacer(Modifier.height(6.dp))
                    Text(donationErrorMessage(strings, error), color = palette.errorBadge, fontSize = 13.sp)
                }

                if (gateway.donationChannel == DonationChannel.EXTERNAL_LINKS) {
                    Spacer(Modifier.height(10.dp))
                    Text(strings.donateExternalLinksNote, color = palette.secondaryText, fontSize = 11.sp, lineHeight = 15.sp)
                }

                if (hasDonated && gateway.sponsorWallChannel != SponsorWallChannel.NONE) {
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(color = palette.border)
                    Spacer(Modifier.height(12.dp))
                    SponsorWallSection(gateway = gateway, supportState = supportState, accent = optionContainer, onAccent = optionContent)
                }

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = palette.border)
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!hasDonated) {
                        TextButton(
                            onClick = { supportState.recordDonation() },
                            modifier = Modifier.weight(1f).height(SUPPORT_BUTTON_HEIGHT)
                        ) {
                            AdaptiveButtonLabel(strings.donateAlreadySupportedButton, color = palette.accent)
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    TextButton(
                        onClick = {
                            gateway.clearDonationError()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f).height(SUPPORT_BUTTON_HEIGHT)
                    ) { AdaptiveButtonLabel(strings.closeBtn, color = palette.accent) }
                }
            }
        }
    }
}

@Composable
fun EliteHatBadge(modifier: Modifier = Modifier) {
    val palette = LocalAppPalette.current
    Box(
        modifier = modifier
            .size(30.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(palette.surfaceElevated)
            .border(1.dp, palette.border, RoundedCornerShape(5.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(ELITE_HAT_EMOJI, fontSize = 17.sp)
    }
}

@Composable
private fun SponsorWallSection(
    gateway: AppSupportGateway,
    supportState: SupportStateRepository,
    accent: Color,
    onAccent: Color
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val published by supportState.publishedSponsorName.collectAsState()
    var name by remember(published) { mutableStateOf(published.orEmpty()) }
    var isSubmitting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    if (gateway.sponsorWallChannel == SponsorWallChannel.NONE) return
    Text(strings.sponsorWallTitle, color = palette.primaryText, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    Spacer(Modifier.height(6.dp))
    Text(strings.sponsorWallBody, color = palette.secondaryText, fontSize = 12.sp, lineHeight = 16.sp)
    published?.let { current ->
        Spacer(Modifier.height(6.dp))
        Text(strings.sponsorListedAs(current), color = palette.primaryText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = name,
        onValueChange = { name = it.take(SponsorNames.MAX_LENGTH + 8); message = null },
        label = { Text(strings.sponsorNicknameLabel) },
        singleLine = true,
        enabled = !isSubmitting,
        modifier = Modifier.fillMaxWidth()
    )
    message?.let { (text, isError) ->
        Spacer(Modifier.height(6.dp))
        Text(text, color = if (isError) palette.errorBadge else palette.accent, fontSize = 12.sp)
    }
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = {
            val normalized = SponsorNames.normalize(name)
            if (normalized == null) {
                message = strings.sponsorInvalidInput to true
                return@Button
            }
            isSubmitting = true
            scope.launch {
                val result = try { gateway.publishSponsorName(normalized) } finally { isSubmitting = false }
                message = when (result) {
                    SponsorSubmitResult.Submitted -> strings.sponsorSubmittedMessage to false
                    is SponsorSubmitResult.Failed -> sponsorFailureMessage(strings, result.reason) to true
                }
            }
        },
        enabled = !isSubmitting,
        modifier = Modifier.fillMaxWidth().height(SUPPORT_BUTTON_HEIGHT),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = onAccent)
    ) {
        if (isSubmitting) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = onAccent)
        } else {
            AdaptiveButtonLabel(strings.sponsorSubmitButton, color = onAccent, fontWeight = FontWeight.SemiBold)
        }
    }
    if (published != null) {
        Spacer(Modifier.height(6.dp))
        TextButton(
            onClick = {
                isSubmitting = true
                scope.launch {
                    val result = try { gateway.removeSponsorName() } finally { isSubmitting = false }
                    message = when (result) {
                        SponsorSubmitResult.Submitted -> strings.sponsorRemovedMessage to false
                        is SponsorSubmitResult.Failed -> sponsorFailureMessage(strings, result.reason) to true
                    }
                }
            },
            enabled = !isSubmitting,
            modifier = Modifier.fillMaxWidth().height(SUPPORT_BUTTON_HEIGHT)
        ) {
            AdaptiveButtonLabel(strings.sponsorRemoveButton, color = palette.errorBadge)
        }
    }
}

@Composable
private fun DonationOptionButton(option: DonationOption, container: Color, content: Color, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
        colors = ButtonDefaults.buttonColors(containerColor = container, contentColor = content)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            AdaptiveButtonLabel(option.label, color = content, maxLines = 1, fontWeight = FontWeight.Bold, textAlign = TextAlign.Start)
            Text(option.detail, color = content.copy(alpha = 0.75f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Icon(AppIcons.OpenInNew, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun CryptoWalletCard(option: DonationOption, onCopy: () -> Unit, onOpenWallet: () -> Unit) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.surfaceElevated)
            .border(1.dp, palette.border, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Text(option.label, color = palette.primaryText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Spacer(Modifier.height(4.dp))
        Text(option.detail, color = palette.secondaryText, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onCopy, shape = RoundedCornerShape(10.dp), modifier = Modifier.heightIn(min = 40.dp)) {
                Icon(AppIcons.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(strings.copyActionButton, fontSize = 13.sp)
            }
            OutlinedButton(onClick = onOpenWallet, shape = RoundedCornerShape(10.dp), modifier = Modifier.heightIn(min = 40.dp)) {
                Icon(AppIcons.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(strings.donateOpenWalletButton, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun OcrGratitudeDialog(
    onAccept: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = palette.surface,
            border = BorderStroke(1.dp, palette.border)
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(strings.ocrGratitudeTitle, color = palette.primaryText, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Text(strings.ocrGratitudeBody, color = palette.secondaryText, fontSize = 14.sp, lineHeight = 20.sp)
                Spacer(Modifier.height(16.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(strings.notNowButton) }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onAccept, shape = RoundedCornerShape(10.dp)) {
                        Text(strings.ocrGratitudeAccept)
                        Spacer(Modifier.width(6.dp))
                        Text(ELITE_HAT_EMOJI)
                    }
                }
            }
        }
    }
}
