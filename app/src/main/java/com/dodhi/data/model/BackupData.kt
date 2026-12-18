package com.dodhi.data.model

data class BackupData(
    val customers: List<Customer>?,
    val transactions: List<DeliveryRecord>?,
    val payments: List<Payment>? = emptyList(),
    val milkSources: List<MilkSource>? = emptyList(),
    val timestamp: Long,
    val version: Int = 1
) {
    fun validate(): String? {
        if (customers.isNullOrEmpty()) return "No customers found in backup"
        if (customers.any { it.name.isBlank() }) return "Found customer with empty name"
        if (customers.any { it.rate < 0 }) return "Found negative rate for customer: ${customers.first { it.rate < 0 }.name}"
        if (customers.any { it.defaultQuantity < 0 }) return "Found negative quantity for customer: ${customers.first { it.defaultQuantity < 0 }.name}"

        val customerIds = customers.map { it.id }.toSet()
        transactions?.forEach { record ->
            if (record.customerId !in customerIds) return "Record references unknown customer ID: ${record.customerId}"
            if (record.quantity < 0) return "Found negative quantity in record for customer ID: ${record.customerId}"
            if (record.amount < 0) return "Found negative amount in record for customer ID: ${record.customerId}"
        }
        payments?.forEach { payment ->
            if (payment.customerId !in customerIds) return "Payment references unknown customer ID: ${payment.customerId}"
            if (payment.amount < 0) return "Found negative payment amount for customer ID: ${payment.customerId}"
        }
        milkSources?.forEach { source ->
            if (source.farmerName.isBlank()) return "Found milk source with empty farmer name"
            if (source.quantity < 0) return "Found negative quantity for milk source: ${source.farmerName}"
            if (source.rate < 0) return "Found negative rate for milk source: ${source.farmerName}"
        }
        return null
    }

    /**
     * True when the backup was produced by a newer app version than the one reading it.
     *
     * Gson silently drops unknown fields, so importing a newer backup here would destroy the
     * fields we don't understand yet — and it would do so *after* the existing data was wiped.
     */
    fun isFromNewerAppVersion(currentVersion: Int = CURRENT_VERSION): Boolean = version > currentVersion

    companion object {
        /** Bump whenever [BackupData] gains a field that must not be lost on restore. */
        const val CURRENT_VERSION = 1
    }
}
