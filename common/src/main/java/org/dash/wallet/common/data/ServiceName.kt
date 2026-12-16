package org.dash.wallet.common.data

object ServiceName {
    const val CrowdNode = "crowdnode" // integration removed; kept for existing tx metadata
    const val Uphold = "uphold"
    const val Coinbase = "coinbase"
    const val CTXSpend = "ctxspend"
    const val PiggyCards = "piggycards"
    const val CardsRelay = "cardsrelay"
    const val Maya = "maya"
    const val Swapkit = "swapkit"
    const val Unknown = "unknown"

    fun isDashSpend(serviceName: String?) = serviceName == CTXSpend || serviceName == PiggyCards || serviceName == CardsRelay
}
