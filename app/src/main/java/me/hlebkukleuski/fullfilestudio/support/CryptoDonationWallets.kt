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

package me.hlebkukleuski.fullfilestudio.support

import java.util.Locale

enum class CryptoNetwork(val ticker: String, val displayName: String, private val addressPattern: Regex) {
    BTC("BTC", "Bitcoin", Regex("^(bc1[02-9ac-hj-np-z]{11,87}|[13][1-9A-HJ-NP-Za-km-z]{25,34})$")),
    ETH("ETH", "Ethereum / EVM", Regex("^0x[0-9a-fA-F]{40}$")),
    XMR("XMR", "Monero", Regex("^[48][1-9A-HJ-NP-Za-km-z]{94}([1-9A-HJ-NP-Za-km-z]{11})?$")),
    SOL("SOL", "Solana", Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$")),
    TON("TON", "TON", Regex("^([UE]Q[A-Za-z0-9_-]{46}|-?[0-9]:[0-9a-fA-F]{64})$"));

    fun isValidAddress(address: String): Boolean = addressPattern.matches(address)

    fun paymentUri(address: String): String = when (this) {
        BTC -> "bitcoin:$address"
        ETH -> "ethereum:$address"
        XMR -> "monero:$address"
        SOL -> "solana:$address"
        TON -> "ton://transfer/$address"
    }

    companion object {
        fun fromTicker(raw: String): CryptoNetwork? {
            val normalized = raw.trim().uppercase(Locale.ROOT)
            return entries.firstOrNull { it.ticker == normalized }
        }
    }
}

data class CryptoDonationWallet(val network: CryptoNetwork, val address: String) {
    val paymentUri: String get() = network.paymentUri(address)
}

object CryptoDonationWallets {

    fun parse(entries: Array<String>): List<CryptoDonationWallet> = entries.mapNotNull(::parseEntry)

    fun parseEntry(entry: String): CryptoDonationWallet? {
        val separator = entry.indexOf(':')
        if (separator <= 0) return null
        val network = CryptoNetwork.fromTicker(entry.substring(0, separator)) ?: return null
        val address = entry.substring(separator + 1).trim()
        if (address.isEmpty() || !network.isValidAddress(address)) return null
        return CryptoDonationWallet(network, address)
    }
}
