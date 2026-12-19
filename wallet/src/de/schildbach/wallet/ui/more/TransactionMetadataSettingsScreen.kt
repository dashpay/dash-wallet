/*
 * Copyright 2025 Dash Core Group.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.ui.more

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import android.content.res.Configuration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import de.schildbach.wallet.service.platform.TxMetadataPublishStatus
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus
import de.schildbach.wallet.ui.txMetadataSaveMessage
import de.schildbach.wallet.ui.txMetadataRestoreMessage
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.Status
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashCheckbox
import org.dash.wallet.common.ui.components.DashRadioButton
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.components.TopNavBase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit

@Composable
fun TransactionMetadataSettingsScreen(
    onBackClick: () -> Unit,
    onInfoButtonClick: () -> Unit,
    onSaveToNetwork: () -> Unit,
    viewModel: TransactionMetadataSettingsPreviewViewModel
) {
    val colors = LocalDashColors.current
    val backgroundColor = colors.backgroundPrimary
    val primaryTextColor = colors.textPrimary
    val secondaryTextColor = colors.textSecondary
    val scrollState = rememberScrollState()
    val dateFormat = SimpleDateFormat.getDateInstance(SimpleDateFormat.MEDIUM)

    val uiState by viewModel.uiState.collectAsState()
    val filterState = uiState.settings
    val lastSaveDate = uiState.lastSaveDate
    val futureSaveDate = uiState.futureSaveDate
    val hasPastTransactionsToSave = uiState.hasPastTransactionsToSave
    val publishingState by remember(viewModel, uiState.lastSaveWorkId) {
        viewModel.observePublishOperation(uiState.lastSaveWorkId ?: "")
    }.collectAsState(Resource.canceled())
    val isSaving = publishingState.status == Status.LOADING
    val currentDate = Date(System.currentTimeMillis())
    val resources = LocalContext.current.resources
    val publish = resources.txMetadataSaveMessage(uiState.publishStatus, publishingState, uiState.futureSaveFailed)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        TopNavBase(
            leadingIcon = ImageVector.vectorResource(R.drawable.ic_menu_chevron),
            onLeadingClick = onBackClick,
            trailingIcon = ImageVector.vectorResource(R.drawable.ic_info),
            trailingIconCircle = false,
            onTrailingClick = onInfoButtonClick,
            centralPart = false
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scrollState)
                .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 60.dp)
        ) {
            // Title and description
            Text(
                text = stringResource(R.string.transaction_metadata_title),
                color = primaryTextColor,
                style = MyTheme.H5Bold
            )
            Text(
                text = stringResource(R.string.transaction_metadata_description),
                modifier = Modifier.padding(top = 4.dp),
                color = secondaryTextColor,
                style = MyTheme.Body2Regular
            )

            Spacer(modifier = Modifier.height(20.dp))

            if (publish != null) {
                MetadataStatusCard(publish.title, publish.detail, warning = publish.warning, busy = uiState.publishStatus == TxMetadataPublishStatus.CHECKING)
            }
            resources.txMetadataRestoreMessage(uiState.restoreStatus)?.let { message ->
                MetadataStatusCard(
                    message.title, message.detail, warning = message.warning,
                    busy = uiState.restoreStatus.result == null, fraction = message.fraction
                )
            }

            // SECTION 1: Select transactions types
            SectionTitle("Select transactions types")
            CardSection {
                // Past transactions checkbox
                DashCheckbox(
                    checked = filterState.savePastTxToNetwork,
                    onCheckedChange = {
                        viewModel.updatePreferences(filterState.copy(savePastTxToNetwork = it))
                    },
                    title = stringResource(R.string.transaction_metadata_past_title),
                    subtitle = if (publish != null) {
                        publish.title
                    } else if (isSaving) {
                        stringResource(R.string.transaction_metadata_past_syncing, dateFormat.format(currentDate))
                    } else if (hasPastTransactionsToSave) {
                        stringResource(R.string.transaction_metadata_past_subtitle, dateFormat.format(currentDate))
                    } else if (lastSaveDate > 0L) {
                        stringResource(
                            R.string.transaction_metadata_past_already_saved,
                            dateFormat.format(Date(lastSaveDate))
                        )
                    } else {
                        stringResource(R.string.transaction_metadata_past_already_saved_none)
                    },
                    enabled = hasPastTransactionsToSave && !isSaving
                )
                // Future transactions checkbox
                DashCheckbox(
                    checked = filterState.saveToNetwork,
                    onCheckedChange = {
                        viewModel.updatePreferences(filterState.copy(saveToNetwork = it))
                    },
                    title = stringResource(R.string.transaction_metadata_future_title),
                    subtitle = if (futureSaveDate > 0L) {
                        stringResource(
                            R.string.transaction_metadata_future_subtitle,
                            dateFormat.format(Date(futureSaveDate))
                        )
                    } else {
                        stringResource(
                            R.string.transaction_metadata_future_subtitle,
                            stringResource(R.string.time_today)
                        )
                    }
                )
            }

            if (filterState.saveToNetwork) {
                Spacer(modifier = Modifier.height(20.dp))

                // SECTION 2: How often to save?
                SectionTitle(R.string.transaction_metadata_save_frequency)
                CardSection {
                    // Radio buttons for frequency
                    stringArrayResource(R.array.transaction_metadata_save_frequency).forEachIndexed { index, s ->
                        DashRadioButton(
                            selected = index == filterState.saveFrequency.ordinal,
                            onClick = {
                                viewModel.updatePreferences(filterState.copy(saveFrequency = TxMetadataSaveFrequency.entries[index]))
                            },
                            text = s
                        )
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // SECTION 3: What to save?
                SectionTitle(R.string.transaction_metadata_what_to_save)
                CardSection {
                    // Checkboxes for data types
                    DashCheckbox(
                        checked = filterState.savePaymentCategory,
                        onCheckedChange = {
                            viewModel.updatePreferences(filterState.copy(savePaymentCategory = it))
                        },
                        title = stringResource(R.string.transaction_metadata_payment_category)
                    )
                    DashCheckbox(
                        checked = filterState.saveTaxCategory,
                        onCheckedChange = {
                            viewModel.updatePreferences(filterState.copy(saveTaxCategory = it))
                        },
                        title = stringResource(R.string.transaction_metadata_tax_category)
                    )
                    DashCheckbox(
                        checked = filterState.saveExchangeRates,
                        onCheckedChange = {
                            viewModel.updatePreferences(filterState.copy(saveExchangeRates = it))
                        },
                        title = stringResource(R.string.transaction_metadata_fiat_prices)
                    )
                    DashCheckbox(
                        checked = filterState.savePrivateMemos,
                        onCheckedChange = {
                            viewModel.updatePreferences(filterState.copy(savePrivateMemos = it))
                        },
                        title = stringResource(R.string.private_memo)
                    )
                    DashCheckbox(
                        checked = filterState.saveGiftcardInfo,
                        onCheckedChange = {
                            viewModel.updatePreferences(filterState.copy(saveGiftcardInfo = it))
                        },
                        title = stringResource(R.string.transaction_metadata_gift_card_data)
                    )
                }
            }
        }

        // Bottom bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(backgroundColor),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(20.dp))
            DashButton(
                onClick = onSaveToNetwork,
                modifier = Modifier
                    .padding(horizontal = 20.dp)
                    .fillMaxWidth(),
                style = Style.FilledBlue,
                text = stringResource(
                    if (filterState.modified && !filterState.saveToNetwork) {
                        R.string.transaction_metadata_save_to_network
                    } else {
                        R.string.save_changes
                    }
                ),
                isEnabled = filterState.modified && filterState.isValid()
            )
            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun MetadataStatusCard(
    title: String, detail: String, warning: Boolean = false, busy: Boolean, fraction: Float? = null
) {
    val colors = LocalDashColors.current
    CardSection {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 14.dp)) {
            Text(
                text = title,
                color = if (warning) colors.systemRed else colors.textPrimary,
                style = MyTheme.Body2Medium
            )
            Text(
                text = detail,
                modifier = Modifier.padding(top = 4.dp),
                color = colors.textSecondary,
                style = MyTheme.Body2Regular
            )
            if (busy) {
                val bar = Modifier.fillMaxWidth().padding(top = 10.dp)
                if (fraction == null) {
                    LinearProgressIndicator(modifier = bar, color = colors.dashBlue)
                } else {
                    LinearProgressIndicator(progress = { fraction }, modifier = bar, color = colors.dashBlue)
                }
            }
        }
    }
    Spacer(Modifier.height(20.dp))
}

@Composable
fun SectionTitle(titleId: Int) {
    val colors = LocalDashColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, bottom = 8.dp)
    ) {
        Text(
            text = stringResource(titleId),
            color = colors.textSecondary,
            style = MyTheme.Typography.FootnoteMedium
        )
    }
}

@Composable
fun SectionTitle(title: String) {
    val colors = LocalDashColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, bottom = 8.dp)
    ) {
        Text(
            text = title,
            color = colors.textSecondary,
            style = MyTheme.Typography.FootnoteMedium
        )
    }
}

@Composable
fun CardSection(content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.backgroundSecondary)
            .padding(horizontal = 8.dp)
    ) {
        content()
    }
}

@Preview(name = "Light", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun TransactionMetadataScreenPreview() {
    val viewModel = object: TransactionMetadataSettingsPreviewViewModel {
        override val uiState: StateFlow<TransactionMetadataSettingsUIState> = MutableStateFlow(
            TransactionMetadataSettingsUIState(
                settings = TransactionMetadataSettings(savePastTxToNetwork = true, saveToNetwork = true, modified = true),
                lastSaveWorkId = UUID.randomUUID().toString(),
                lastSaveDate = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2),
                futureSaveDate = System.currentTimeMillis(),
                restoreStatus = TxMetadataRestoreStatus(
                    phase = TxMetadataRestoreStatus.Phase.IMPORTING, fetched = 101, pending = 101, applied = 50
                ),
                hasPastTransactionsToSave = true
            )
        )
        override fun updatePreferences(settings: TransactionMetadataSettings) {}
        override fun observePublishOperation(workId: String): Flow<Resource<WorkInfo>>  = MutableStateFlow(Resource.canceled())
    }
    DashWalletTheme {
        TransactionMetadataSettingsScreen({}, {}, {}, viewModel)
    }
}
