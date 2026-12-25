/*
 * Copyright 2023 Dash Core Group.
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
package de.schildbach.wallet.ui.username.adapters

import android.util.TypedValue.COMPLEX_UNIT_SP
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.service.platform.DpnsNames
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.UsernameRequestDateViewBinding
import de.schildbach.wallet_test.databinding.UsernameRequestGroupViewBinding
import de.schildbach.wallet_test.databinding.UsernameRequestViewBinding
import org.dash.wallet.common.ui.setRoundedRippleBackground
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.temporal.ChronoUnit

import java.util.Date
import java.util.Locale

fun Button.setVoteThemeColors(
    backgroundStyle: Int,
    textColor: Int
) {
    setRoundedRippleBackground(backgroundStyle)
    setTextColor(context.getColor(textColor))
    setTextSize(COMPLEX_UNIT_SP, 12.0f)
}

private fun setVoteThemeColors(
    button: LinearLayout,
    textView: TextView,
    imageView: ImageView,
    backgroundStyle: Int,
    textColor: Int,
    iconResource: Int
) {
    button.setRoundedRippleBackground(backgroundStyle)
    textView.setTextColor(textView.context.getColor(textColor))
    textView.setTextSize(COMPLEX_UNIT_SP, 12.0f)
    imageView.setImageResource(iconResource)
}

class UsernameRequestGroupAdapter(
    private val usernameDetailsClickListener: (UsernameRequest) -> Unit,
    private val voteClickListener: (UsernameRequest) -> Unit
): ListAdapter<UsernameRequestRowView, AbstractUsernameRequestGroupViewHolder>(
    DiffCallback()
) {
    companion object {
        private const val DATE_TYPE = 0
        private const val GROUP_TYPE = 1
    }
    class DiffCallback : DiffUtil.ItemCallback<UsernameRequestRowView>() {
        override fun areItemsTheSame(oldItem: UsernameRequestRowView, newItem: UsernameRequestRowView): Boolean {
            return oldItem is UsernameRequestGroupView &&
                    newItem is UsernameRequestGroupView &&
                    oldItem.username == newItem.username || oldItem.localDate == newItem.localDate
        }

        override fun areContentsTheSame(oldItem: UsernameRequestRowView, newItem: UsernameRequestRowView): Boolean {
            return oldItem == newItem
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when {
            currentList[position] is UsernameRequestGroupView -> GROUP_TYPE
            else -> DATE_TYPE
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AbstractUsernameRequestGroupViewHolder {
        return when (viewType) {
            GROUP_TYPE -> {
                val binding = UsernameRequestGroupViewBinding.inflate(

                    LayoutInflater.from(parent.context),
                    parent,
                    false
                )
                UsernameRequestGroupViewHolder(binding)
            }

            DATE_TYPE -> {
                val binding = UsernameRequestDateViewBinding.inflate(
                    LayoutInflater.from(parent.context),
                    parent,
                    false
                )
                DateViewHolder(binding)
            }
            else -> error("unknown viewType $viewType")
        }
    }

    override fun onBindViewHolder(holder: AbstractUsernameRequestGroupViewHolder, position: Int) {
        when (val item = currentList[position]) {
            is UsernameRequestGroupView -> {
                val hasMoreThanOneRequest = item.requests.size > 1
                holder as UsernameRequestGroupViewHolder
                holder.bind(item, usernameDetailsClickListener, voteClickListener)
                holder.binding.root.setOnClickListener {
                    // expand if there is more than 1 request, otherwise show details on click
                    if (hasMoreThanOneRequest) {
                        val index = currentList.indexOfFirst { it is UsernameRequestGroupView && it.username == item.username }
                        item.isExpanded = !item.isExpanded
                        notifyItemChanged(index)
                    } else {
                        usernameDetailsClickListener.invoke(item.requests.first())
                    }
                }
            }
            is UsernameRequestRowView -> {
                holder as DateViewHolder
                holder.bind(item)
            }
        }
    }
}

abstract class AbstractUsernameRequestGroupViewHolder(view: View): RecyclerView.ViewHolder(view)

class DateViewHolder(
    val binding: UsernameRequestDateViewBinding
): AbstractUsernameRequestGroupViewHolder(binding.root) {
    fun bind(row: UsernameRequestRowView) {
        val now = LocalDate.now()
        val isToday = now == row.localDate
        val isTomorrow = !isToday && row.localDate == now.plusDays(1)

        binding.dateHeading.text = when {
            isToday -> binding.root.context.getString(R.string.voting_period_ends_today)
            isTomorrow -> binding.root.context.getString(R.string.voting_period_ends_tomorrow)
            else -> binding.root.context.getString(
                R.string.voting_period_ends_in_days,
                ChronoUnit.DAYS.between(now, row.localDate)
            )
        }
    }
}

class UsernameRequestGroupViewHolder(
    val binding: UsernameRequestGroupViewBinding
): AbstractUsernameRequestGroupViewHolder(binding.root) {
    fun bind(option: UsernameRequestGroupView, usernameClickListener: (UsernameRequest) -> Unit, voteClickListener: (UsernameRequest) -> Unit) {
        val hasMoreThanOneRequest = option.requests.size > 1
        binding.username.text = option.username
        binding.requestsAmount.isVisible = hasMoreThanOneRequest
        binding.requestsAmount.text = binding.root.resources.getString(R.string.n_requests, option.requests.size)
        binding.requestsList.isVisible = option.isExpanded
        binding.chevron.isVisible = hasMoreThanOneRequest
        binding.chevron.rotation = if (option.isExpanded) 90f else 270f
        binding.linkBadge.isVisible = !hasMoreThanOneRequest && option.requests.first().link != null
        binding.linkIncluded.isVisible = !hasMoreThanOneRequest && option.requests.first().link != null

        val context = binding.root.context
        binding.blocksButtonText.text = option.lockVotes().toString()
        binding.blocksButtonContainer.setOnClickListener {
            usernameClickListener.invoke(UsernameRequest.block(option.username, DpnsNames.normalizeLabel(option.username)))
        }
        binding.approvalsButtonContainer.isVisible = !hasMoreThanOneRequest
        binding.approvalsButtonText.text = option.requests.maxOf { it.votes }.toString()
        binding.approvalsButtonContainer.setOnClickListener {
            // vote for the first request, which is the only request
            voteClickListener.invoke(option.requests.first())
        }

        // change the button colors based on our vote(s)
        when (option.lastVote?.type?.lowercase()) {
            UsernameVote.APPROVE -> {
                binding.blocksButtonText.text = option.lockVotes().toString()
                setVoteThemeColors(binding.blocksButtonContainer, binding.blocksButtonText, binding.blocksButtonIcon, R.style.PrimaryButtonTheme_Large_LightRed, R.color.red, R.drawable.ic_thumb_down_red)
                setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_Blue, R.color.dash_white, R.drawable.ic_thumb_up_white)
            }
            UsernameVote.LOCK -> {
                binding.blocksButtonText.text = option.lockVotes().toString()
                setVoteThemeColors(binding.blocksButtonContainer, binding.blocksButtonText, binding.blocksButtonIcon, R.style.PrimaryButtonTheme_Large_Red, R.color.dash_white, R.drawable.ic_thumb_down_white)
                setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_LightBlue, R.color.dash_blue, R.drawable.ic_thumb_up_blue)
            }
            else -> {
                binding.blocksButtonText.text = option.lockVotes().toString()
                setVoteThemeColors(binding.blocksButtonContainer, binding.blocksButtonText, binding.blocksButtonIcon, R.style.PrimaryButtonTheme_Large_LightRed, R.color.red, R.drawable.ic_thumb_down_red)
                setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_LightBlue, R.color.dash_blue, R.drawable.ic_thumb_up_blue)
            }
        }

        if (option.isExpanded) {
            val adapter = UsernameRequestAdapter(
                option.votes,
                { request -> usernameClickListener.invoke(request) },
                { request -> voteClickListener.invoke(request) }
            )
            binding.requestsList.adapter = adapter
            adapter.submitList(option.requests)
        }
    }
}

class UsernameRequestAdapter(
    private var votes: List<UsernameVote>,
    private val clickListener: (UsernameRequest) -> Unit,
    private val voteClickListener: (UsernameRequest) -> Unit
) : ListAdapter<UsernameRequest, AbstractUsernameRequestViewHolder>(DiffCallback()) {
    class DiffCallback : DiffUtil.ItemCallback<UsernameRequest>() {
        override fun areItemsTheSame(oldItem: UsernameRequest, newItem: UsernameRequest): Boolean {
            return oldItem.requestId == newItem.requestId
        }

        override fun areContentsTheSame(oldItem: UsernameRequest, newItem: UsernameRequest): Boolean {
            return oldItem == newItem
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AbstractUsernameRequestViewHolder {
        if (viewType == 0) {
            val binding = UsernameRequestViewBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )

            return UsernameRequestViewHolder(binding)
        } else {
            error("invalid viewType: $viewType")
        }
    }

    override fun getItemViewType(position: Int): Int {
        return if (getItem(position).requestId == "") {
            1
        } else {
            0
        }
    }

    override fun onBindViewHolder(holder: AbstractUsernameRequestViewHolder, position: Int) {
        val item = currentList[position]
        holder.bind(item, votes)

        holder.setOnClickListener(item, {
                clickListener.invoke(item)
            }, {
                voteClickListener.invoke(item)
            }
        )
    }

    fun updateVotes(votes: List<UsernameVote>) {
        this.votes = votes
        currentList
            .indexOfFirst { it.normalizedLabel == votes.first().username }
            ?.let {
                notifyItemChanged(it)
            }
    }
}
abstract class AbstractUsernameRequestViewHolder(root: View): RecyclerView.ViewHolder(root) {
    abstract fun bind(request: UsernameRequest, votes: List<UsernameVote>)
    abstract fun setOnClickListener(usernameRequest: UsernameRequest, listener: (UsernameRequest) -> Unit, voteClickListener: (UsernameRequest) -> Unit)
}

class UsernameRequestViewHolder(
    val binding: UsernameRequestViewBinding
): AbstractUsernameRequestViewHolder(binding.root) {
    override fun bind(request: UsernameRequest, votes: List<UsernameVote>) {
        val dateFormat = SimpleDateFormat("dd MMM yyyy · hh:mm a", Locale.getDefault())
        binding.dateRegistered.text = dateFormat.format(Date(request.createdAt))

        binding.approvalsButtonText.text = request.votes.toString()
        val lastVote = votes.lastOrNull()
        when (lastVote?.type) {
            UsernameVote.APPROVE -> {
                if (lastVote.identity == request.identity) {
                    setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_Blue, R.color.dash_white, R.drawable.ic_thumb_up_white)
                } else {
                    setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_LightBlue, R.color.dash_blue, R.drawable.ic_thumb_up_blue)
                }
            }
            UsernameVote.LOCK, UsernameVote.ABSTAIN -> {
                setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_LightBlue, R.color.dash_blue, R.drawable.ic_thumb_up_blue)
            }
            else -> {
                setVoteThemeColors(binding.approvalsButtonContainer, binding.approvalsButtonText, binding.approvalsButtonIcon, R.style.PrimaryButtonTheme_Large_LightBlue, R.color.dash_blue, R.drawable.ic_thumb_up_blue)
            }
        }

        binding.linkBadge.isGone = request.link.isNullOrEmpty()
        binding.linkIncluded.isGone = request.link.isNullOrEmpty()
    }

    override fun setOnClickListener(usernameRequest: UsernameRequest, listener: (UsernameRequest) -> Unit, voteClickListener: (UsernameRequest) -> Unit) {
        binding.root.setOnClickListener {
            listener.invoke(usernameRequest)
        }
        binding.approvalsButtonContainer.setOnClickListener {
            voteClickListener.invoke(usernameRequest)
        }
    }
}

