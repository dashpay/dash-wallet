/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.ui.more.connections.sign.isSignedRowId
import android.content.res.Resources
import android.graphics.Paint
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Space
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.isUnknownDateHistoryRow
import de.schildbach.wallet.ui.transactions.TransactionGroupHeaderViewHolder
import de.schildbach.wallet.ui.transactions.TransactionRowView
import de.schildbach.wallet.ui.transactions.TxResourceMapper
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.TransactionGroupHeaderBinding
import de.schildbach.wallet_test.databinding.TransactionRowBinding
import org.bitcoinj.core.*
import org.bitcoinj.utils.ExchangeRate
import org.dash.wallet.common.money.MonetaryFormat
import org.dash.wallet.common.data.entity.SwapOrderStatus
import org.dash.wallet.common.ui.avatar.ProfilePictureDisplay
import org.dash.wallet.common.ui.avatar.UserAvatarPlaceholderDrawable
import org.dash.wallet.common.ui.setRoundedBackground
import org.dash.wallet.common.util.GenericUtils
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

open class HistoryViewHolder(root: View): RecyclerView.ViewHolder(root)

/**
 * View type for rows the adapter can't resolve to an item: positions RecyclerView asks about
 * while a paging diff is still being dispatched (stale layout positions during replay churn)
 * or a null item from [PagingDataAdapter.getItem]. Must never collide with an `R.layout` id —
 * those are always positive resource ids.
 */
private const val VIEW_TYPE_PLACEHOLDER = 0

/**
 * ViewHolder for a single transaction row.
 *
 * Extracted as a top-level class so it can be shared between [TransactionAdapter]
 * (a [PagingDataAdapter] used for the live Room-backed path) and [CacheTransactionAdapter]
 * (a plain [ListAdapter] used during the fast cache-display phase).
 *
 * @param itemCountFn  Returns the current adapter item count (used for last-in-group detection).
 * @param getItemFn    Returns the item at the given position, or null if out of range.
 */
class TransactionViewHolder(
    val binding: TransactionRowBinding,
    private val resources: Resources,
    private val drawBackground: Boolean,
    private val dashFormat: MonetaryFormat,
    private val itemCountFn: () -> Int,
    private val getItemFn: (Int) -> HistoryRowView?,
    private val clickListener: (HistoryRowView, Int, Boolean) -> Unit
) : HistoryViewHolder(binding.root) {
    private val iconSize = resources.getDimensionPixelSize(R.dimen.transaction_icon_size)
    private val resourceMapper = TxResourceMapper()
    private val contentColor = resources.getColor(R.color.content_primary, null)
    private val colorSecondaryStatus = resources.getColor(R.color.orange, null)

    // The time's trailing gap to the route/status chips, as transaction_row.xml sets it.
    private val timePaddingEnd = binding.time.paddingEnd
    private val timeMarginEnd = (binding.time.layoutParams as? ViewGroup.MarginLayoutParams)?.marginEnd ?: 0

    init {
        binding.fiatView.setApplyMarkup(false)
    }

    fun bind(txView: TransactionRowView, position: Int) {
        val isLastInGroup = itemCountFn() <= position + 1 || getItemFn(position + 1) !is TransactionRowView

        if (drawBackground) {
            binding.root.background = if (isLastInGroup) {
                ResourcesCompat.getDrawable(resources, R.drawable.selectable_rectangle_white_bottom_radius, null)
            } else {
                ResourcesCompat.getDrawable(resources, R.drawable.selectable_rectangle_white, null)
            }
        } else {
            binding.root.updatePadding(
                top = resources.getDimensionPixelOffset(
                    if (position == 0) {
                        R.dimen.transaction_row_extended_padding
                    } else {
                        R.dimen.transaction_row_vertical_padding
                    }
                )
            )
        }

        binding.root.updatePadding(
            bottom = resources.getDimensionPixelOffset(
                if (isLastInGroup) {
                    R.dimen.transaction_row_extended_padding
                } else {
                    R.dimen.transaction_row_vertical_padding
                }
            )
        )

        setIcon(txView)
        setPrimaryStatus(txView)
        setSecondaryStatus(txView)
        setSwapStatus(txView)
        setRouteLabel(txView.routeLabel)
        setValue(txView.value, txView.hasErrors, txView.signless)
        // A signless internal move shows its fiat value unsigned too.
        setFiatValue(if (txView.signless && txView.value.isNegative) txView.value.negate() else txView.value, txView.exchangeRate)
        // An undated shielded row's time is only its sort key: show no time.
        val undated = isUnknownDateHistoryRow(txView.id, txView.time)
        if (undated) {
            binding.time.text = ""
        } else {
            setTime(txView.time, resourceMapper.dateTimeFormat)
        }
        // An empty time keeps its line (the chips and comment align to it) but not its
        // trailing gap, so the chips start where the time would.
        binding.time.updatePaddingRelative(end = if (undated) 0 else timePaddingEnd)
        binding.time.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            marginEnd = if (undated) 0 else timeMarginEnd
        }
        setDetails(txView.transactionAmount)
        setComment(txView.comment)
    }

    private fun setIcon(txView: TransactionRowView) {
        val iconBackground = txView.iconBackground
        val icon = txView.icon
        val contact = txView.contact

        if (contact != null) {
            binding.primaryIcon.background = null
            binding.primaryIcon.setPadding(0, 0, 0, 0)
            // Fall back to the SAME generated default avatar the profile screens show
            // (a colored circle with the username's first letter) instead of the gray
            // ic_avatar silhouette, for a contact whose avatarUrl is blank or fails to
            // load. Mirrors ProfilePictureDisplay's default path (UserAvatarPlaceholderDrawable).
            val username = contact.username
            val fallbackAvatar = ResourcesCompat.getDrawable(resources, R.drawable.ic_avatar, null)
            val defaultAvatar = if (username.isNotEmpty()) {
                UserAvatarPlaceholderDrawable.getDrawable(
                    itemView.context,
                    username[0],
                    (iconSize * ProfilePictureDisplay.FONT_SIZE_RATIO).toInt()
                ) ?: fallbackAvatar
            } else {
                fallbackAvatar
            }
            if (contact.avatarUrl.isNotEmpty()) {
                binding.primaryIcon.load(contact.avatarUrl) {
                    transformations(RoundedCornersTransformation(iconSize * 2.toFloat()))
                    placeholder(defaultAvatar)
                    error(defaultAvatar)
                }
            } else {
                binding.primaryIcon.setImageDrawable(defaultAvatar)
            }
            binding.primaryIcon.setOnClickListener {
                // Only treat the tap as a profile click when the contact carries a real
                // userId (a defensively-reconstructed cache contact may have ""); the
                // fragment's handler otherwise opens the transaction detail.
                clickListener.invoke(txView, 0, contact.userId.isNotEmpty())
            }

            binding.secondaryIcon.isVisible = true
            binding.secondaryIcon.setImageResource(icon)
        } else if (txView.iconBitmap != null) {
            binding.primaryIcon.updatePadding(0, 0, 0, 0)
            binding.primaryIcon.background = null
            binding.primaryIcon.load(txView.iconBitmap) {
                transformations(RoundedCornersTransformation(iconSize * 2.toFloat()))
            }
            binding.primaryIcon.setOnClickListener { }
            binding.secondaryIcon.isVisible = true
            binding.secondaryIcon.setImageResource(icon)
        } else {
            val padding = resources.getDimensionPixelOffset(R.dimen.transaction_icon_padding)
            binding.primaryIcon.updatePadding(padding, padding, padding, padding)
            binding.primaryIcon.setRoundedBackground(iconBackground!!)
            binding.primaryIcon.load(icon)
            binding.primaryIcon.setOnClickListener { }
            binding.secondaryIcon.isVisible = false
        }
    }

    private fun setPrimaryStatus(txView: TransactionRowView) {
        if (txView.contact != null) {
            val name = txView.contact.displayName.ifEmpty { txView.contact.username }
            // A signed request's row says itself that it was sent, and to whom.
            val title = txView.title?.takeIf { isSignedRowId(txView.id) }?.format(resources)
            binding.primaryStatus.text = title ?: name
        } else if (txView.title != null) {
            binding.primaryStatus.text = txView.title!!.format(resources)
        } else {
            binding.primaryStatus.text = null
        }

        binding.primaryStatus.setTextColor(contentColor)
    }

    private fun setSecondaryStatus(txView: TransactionRowView) {
        if (txView.statusRes > 0) {
            binding.secondaryStatus.text = resources.getString(txView.statusRes)
            binding.secondaryStatus.setTextColor(colorSecondaryStatus)
        } else if (!txView.statusText.isNullOrEmpty()) {
            binding.secondaryStatus.text = txView.statusText
            binding.secondaryStatus.setTextColor(colorSecondaryStatus)
        } else {
            binding.secondaryStatus.text = null
        }
    }

    private fun setSwapStatus(txView: TransactionRowView) {
        val textRes = when (txView.swapStatus) {
            null, SwapOrderStatus.COMPLETED -> 0
            SwapOrderStatus.REFUNDED -> R.string.transaction_row_status_refunded
            SwapOrderStatus.FAILED -> R.string.transaction_row_status_failed
            else -> R.string.transaction_row_status_processing
        }
        binding.swapStatus.isVisible = textRes != 0
        if (textRes != 0) {
            binding.swapStatus.setText(textRes)
        }
    }

    private fun setRouteLabel(routeLabel: String?) {
        binding.routeLabel.isVisible = !routeLabel.isNullOrEmpty()
        binding.routeLabel.text = routeLabel.orEmpty()
    }

    private fun setDetails(transactionAmount: Int) {
        if (transactionAmount > 1) {
            binding.details.isVisible = true
            binding.details.text = resources.getString(R.string.transaction_count, transactionAmount)
        } else {
            binding.details.isVisible = false
        }
    }

    private fun setComment(comment: String) {
        binding.comment.text = comment
        binding.comment.isVisible = comment.isNotEmpty()
    }

    private fun setTime(time: Long, dateTimeFormat: Int) {
        binding.time.text = DateUtils.formatDateTime(
            itemView.context,
            time,
            dateTimeFormat
        )
    }

    /**
     * The amount with its +/− sign, or without one for a [signless] internal move (an
     * own-balance transfer: nothing was gained or lost, whatever the stored sign).
     */
    private fun setValue(value: org.bitcoinj.core.Coin, hasErrors: Boolean, signless: Boolean) {
        val sign = historyAmountSign(value, signless)
        binding.signal.isVisible = sign != null
        binding.signal.text = sign.orEmpty()
        binding.value.text = dashFormat.format(if (value.isNegative) value.negate() else value)

        if (hasErrors) {
            binding.value.paintFlags = binding.value.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        } else {
            binding.value.paintFlags = binding.value.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        }
    }

    private fun setFiatValue(value: org.bitcoinj.core.Coin, exchangeRate: ExchangeRate?) {
        if (!value.isZero) {
            if (exchangeRate != null) {
                val exchangeCurrencyCode = GenericUtils.currencySymbol(exchangeRate.fiat.currencyCode)
                binding.fiatView.setFiatAmount(
                    value,
                    exchangeRate,
                    Constants.LOCAL_FORMAT,
                    exchangeCurrencyCode
                )
                binding.fiatView.isVisible = true
                binding.rateNotAvailable.isVisible = false
            } else {
                binding.fiatView.isVisible = false
                binding.rateNotAvailable.isVisible = true
            }
        } else {
            binding.fiatView.isVisible = false
            binding.rateNotAvailable.isVisible = false
        }
    }
}

/**
 * The +/− shown before a history row's amount, or null for none: a zero amount and
 * a [signless] internal move (own balances on both sides) carry no sign. Pure.
 */
internal fun historyAmountSign(value: Coin, signless: Boolean): String? = when {
    signless || value.isZero -> null
    value.isPositive -> "+"
    else -> "−"
}

/** Shared [DiffUtil.ItemCallback] for both [TransactionAdapter] and [CacheTransactionAdapter]. */
class HistoryRowDiffCallback : DiffUtil.ItemCallback<HistoryRowView>() {
    override fun areItemsTheSame(oldItem: HistoryRowView, newItem: HistoryRowView): Boolean {
        val sameTransactions = (oldItem is TransactionRowView && newItem is TransactionRowView) &&
            oldItem.id == newItem.id
        return sameTransactions || oldItem == newItem
    }

    override fun areContentsTheSame(oldItem: HistoryRowView, newItem: HistoryRowView): Boolean {
        return oldItem == newItem
    }
}

/**
 * Room/Paging3-backed adapter for the live transaction list.
 * Used after the wallet finishes loading and [MainViewModel] transitions to [TxDataSource.RoomLive].
 */
class TransactionAdapter(
    private val dashFormat: MonetaryFormat,
    private val resources: Resources,
    private val drawBackground: Boolean = false,
    private val clickListener: (HistoryRowView, Int, Boolean) -> Unit
) : PagingDataAdapter<HistoryRowView, HistoryViewHolder>(HistoryRowDiffCallback()) {

    // Keep for backwards compatibility (TransactionGroupDetailsFragment uses it)
    class DiffCallback : DiffUtil.ItemCallback<HistoryRowView>() {
        override fun areItemsTheSame(oldItem: HistoryRowView, newItem: HistoryRowView) =
            HistoryRowDiffCallback().areItemsTheSame(oldItem, newItem)
        override fun areContentsTheSame(oldItem: HistoryRowView, newItem: HistoryRowView) =
            HistoryRowDiffCallback().areContentsTheSame(oldItem, newItem)
    }

    override fun getItemViewType(position: Int): Int {
        if (position !in 0 until itemCount) {
            return VIEW_TYPE_PLACEHOLDER
        }

        return when (getItem(position)) {
            is TransactionRowView -> R.layout.transaction_row
            is HistoryRowView -> R.layout.transaction_group_header
            else -> VIEW_TYPE_PLACEHOLDER
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder =
        createHistoryViewHolder(parent, viewType, resources, drawBackground, dashFormat,
            { itemCount }, { pos -> getItemOrNull(pos) }, clickListener)

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) =
        bindHistoryViewHolder(holder, getItemOrNull(position), position, clickListener)

    /** [PagingDataAdapter.getItem] throws for out-of-range positions — never let it. */
    private fun getItemOrNull(position: Int): HistoryRowView? =
        if (position in 0 until itemCount) getItem(position) else null
}

/**
 * Plain [ListAdapter] for the cache display phase — shown immediately on startup before the wallet
 * finishes loading.  Uses [ListAdapter.submitList] which is a single background DiffUtil + one
 * main-thread handler post, far cheaper than [PagingDataAdapter.submitData]'s coroutine chain.
 *
 * Shares [TransactionViewHolder] with [TransactionAdapter].
 */
class CacheTransactionAdapter(
    private val dashFormat: MonetaryFormat,
    private val resources: Resources,
    private val drawBackground: Boolean = false,
    private val clickListener: (HistoryRowView, Int, Boolean) -> Unit
) : ListAdapter<HistoryRowView, HistoryViewHolder>(HistoryRowDiffCallback()) {

    override fun getItemViewType(position: Int): Int {
        return when (currentList.getOrNull(position)) {
            is TransactionRowView -> R.layout.transaction_row
            is HistoryRowView -> R.layout.transaction_group_header
            else -> VIEW_TYPE_PLACEHOLDER
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder =
        createHistoryViewHolder(parent, viewType, resources, drawBackground, dashFormat,
            { itemCount }, { pos -> currentList.getOrNull(pos) }, clickListener)

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) =
        bindHistoryViewHolder(holder, currentList.getOrNull(position), position, clickListener)
}

private fun createHistoryViewHolder(
    parent: ViewGroup,
    viewType: Int,
    resources: Resources,
    drawBackground: Boolean,
    dashFormat: MonetaryFormat,
    itemCountFn: () -> Int,
    getItemFn: (Int) -> HistoryRowView?,
    clickListener: (HistoryRowView, Int, Boolean) -> Unit
): HistoryViewHolder {
    val inflater = LayoutInflater.from(parent.context)
    return when (viewType) {
        R.layout.transaction_row -> {
            val binding = TransactionRowBinding.inflate(inflater, parent, false)
            TransactionViewHolder(binding, resources, drawBackground, dashFormat, itemCountFn, getItemFn, clickListener)
        }
        R.layout.transaction_group_header -> {
            val binding = TransactionGroupHeaderBinding.inflate(inflater, parent, false)
            TransactionGroupHeaderViewHolder(binding)
        }
        // VIEW_TYPE_PLACEHOLDER (and anything unexpected): an inert zero-size holder.
        // Never throw here — RecyclerView may ask about stale positions mid-diff.
        else -> HistoryViewHolder(Space(parent.context))
    }
}

private fun bindHistoryViewHolder(
    holder: HistoryViewHolder,
    item: HistoryRowView?,
    position: Int,
    clickListener: (HistoryRowView, Int, Boolean) -> Unit
) {
    item ?: return
    when (holder) {
        is TransactionViewHolder -> {
            if (item !is TransactionRowView) return  // stale viewType mid-diff — skip, rebind follows
            holder.bind(item, position)
            holder.binding.root.setOnClickListener { clickListener.invoke(item, position, false) }
        }
        is TransactionGroupHeaderViewHolder -> {
            if (item.isDateUnknown) {
                holder.bindDateUnknown()
            } else {
                val date = item.localDate ?: return
                holder.bind(date)
            }
            holder.binding.root.setOnClickListener { clickListener.invoke(item, position, false) }
        }
    }
}