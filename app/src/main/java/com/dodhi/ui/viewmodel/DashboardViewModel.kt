package com.dodhi.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.os.Environment
import com.dodhi.data.DodhiDatabase
import com.dodhi.data.model.Customer
import com.dodhi.data.model.DeliveryRecord
import com.dodhi.data.model.BackupData
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.io.File
import java.util.*
import java.text.SimpleDateFormat

import com.dodhi.data.model.Payment
import com.dodhi.data.model.MilkSource
import com.dodhi.util.PdfManager
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import android.content.Intent
import android.net.Uri

/** Upper bound for a backup file (bytes) — also used as the read cap while streaming. */
private const val MAX_BACKUP_BYTES = 10 * 1024 * 1024

/** How many exported backup copies are kept on disk. */
private const val KEEP_BACKUP_COPIES = 5

class DashboardViewModel(application: Application) : AndroidViewModel(application) {
    private val db = DodhiDatabase.getDatabase(application)
    private val dao = db.dodhiDao()

    private val prefs = application.getSharedPreferences("dodhi_prefs", Context.MODE_PRIVATE)
    
    private val _milkmanName = MutableStateFlow(prefs.getString("milkman_name", "Dodhi Village") ?: "Dodhi Village")
    val milkmanName: StateFlow<String> = _milkmanName.asStateFlow()

    private val _isMusicEnabled = MutableStateFlow(prefs.getBoolean("music_enabled", true))
    val isMusicEnabled: StateFlow<Boolean> = _isMusicEnabled.asStateFlow()

    fun updateMilkmanName(name: String) {
        _milkmanName.value = name
        prefs.edit().putString("milkman_name", name).apply()
    }

    fun toggleMusic(enabled: Boolean) {
        _isMusicEnabled.value = enabled
        prefs.edit().putBoolean("music_enabled", enabled).apply()
    }

    val customers: StateFlow<List<Customer>> = dao.getAllCustomers()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun getCustomer(id: Long): Flow<Customer?> = dao.getCustomerById(id)
    
    fun getRecordsForCustomer(id: Long): Flow<List<DeliveryRecord>> = dao.getRecordsForCustomer(id)
    
    fun getPaymentsForCustomer(id: Long): Flow<List<Payment>> = dao.getPaymentsForCustomer(id)

    private val _selectedDate = MutableStateFlow(Calendar.getInstance())
    val selectedDate: StateFlow<Calendar> = _selectedDate.asStateFlow()

    val dailyRecords: StateFlow<List<DeliveryRecord>> = selectedDate.flatMapLatest { date ->
        val start = (date.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val end = start + 86400000 // Exclusive end with DAO '< :end'
        dao.getRecordsInPeriod(start, end)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val customersByLocality: Flow<Map<String, List<Customer>>> = customers.map { list ->
        list.groupBy { it.locality }.toSortedMap()
    }

    fun getDailyProgress(): Flow<Progress> {
        val date = (_selectedDate.value.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        
        return combine(customers, dao.getRecordsInPeriod(date, date + 86400000)) { customers: List<Customer>, records: List<DeliveryRecord> ->
            val deliveredLiters = records.filter { it.type == "Delivered" || it.type == "Extra" }.sumOf { it.quantity }
            val expectedLiters = customers.sumOf { it.defaultQuantity }
            
            Progress(deliveredLiters, expectedLiters)
        }
    }

    data class Progress(val delivered: Double, val expected: Double)


    fun setSelectedDate(calendar: Calendar) {
        _selectedDate.value = calendar
    }

    fun refreshToToday() {
        _selectedDate.value = Calendar.getInstance()
    }

    val todayLitersNeeded: StateFlow<Double> = customers.map { list ->
        list.sumOf { it.defaultQuantity }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    val todayTotalCollected: StateFlow<Double> = selectedDate.flatMapLatest { date ->
        val start = (date.clone() as Calendar).apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        val end = start + 86400000
        dao.getRecordsInPeriod(start, end).map { records ->
            records.filter { it.type == "Delivered" || it.type == "Extra" }.sumOf { it.quantity }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    val todayLitersDelivered: StateFlow<Double> = dailyRecords.map { list ->
        list.filter { it.type == "Delivered" || it.type == "Extra" }.sumOf { it.quantity }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    val todayDeliveriesCount: StateFlow<Int> = dailyRecords.map { list ->
        list.filter { it.type == "Delivered" || it.type == "Extra" }.size
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    fun getCustomerBalance(customerId: Long): Flow<Double> {
        return combine(
            dao.getCustomerById(customerId),
            dao.getRecordsForCustomer(customerId),
            dao.getPaymentsForCustomer(customerId)
        ) { customer, records, payments ->
            if (customer == null) return@combine 0.0
            val recordSum = records.sumOf { it.amount }
            val paymentSum = payments.sumOf { it.amount }
            
            // Core Balance Logic: 
            // records.amount is the financial value of milk (Quantity * Rate at that time)
            // payments.amount is actual cash exchange
            
            if (customer.isProvider) {
                // SELLER: We buy milk. recordSum is what we owe them for milk.
                // paymentSum is what we already paid them.
                // Balance > 0 means we still owe them.
                recordSum - paymentSum
            } else {
                // BUYER: We sell milk. recordSum is what they owe us for milk.
                // paymentSum is what they already paid us.
                // Balance > 0 means they still owe us.
                recordSum - paymentSum
            }
        }
    }

    /** Total liters of milk delivered/received for this customer (all time, excludes Naga). */
    fun getTotalLiters(customerId: Long): Flow<Double> {
        return dao.getRecordsForCustomer(customerId).map { records ->
            records.filter { it.type != "Naga" }.sumOf { it.quantity }
        }
    }

    /** Total milk volume (Liters) for the current month. */
    fun getMonthlyLiters(customerId: Long): Flow<Double> {
        val (start, end) = MonthYear(Calendar.getInstance().get(Calendar.YEAR), Calendar.getInstance().get(Calendar.MONTH)).toCalendarRange()
        return dao.getRecordsInPeriod(start, end).map { list ->
            list.filter { it.customerId == customerId && it.type != "Naga" }.sumOf { it.quantity }
        }
    }

    /** Total financial bill (PKR) for the current month. */
    fun getMonthlyBill(customerId: Long): Flow<Double> {
        val (start, end) = MonthYear(Calendar.getInstance().get(Calendar.YEAR), Calendar.getInstance().get(Calendar.MONTH)).toCalendarRange()
        return dao.getRecordsInPeriod(start, end).map { list ->
            list.filter { it.customerId == customerId }.sumOf { it.amount }
        }
    }

    /** Data class representing a month/year key for reports */
    data class MonthYear(val year: Int, val month: Int) : Comparable<MonthYear> {
        override fun compareTo(other: MonthYear): Int {
            return if (year != other.year) year.compareTo(other.year)
            else month.compareTo(other.month)
        }
        /**
         * Half-open range for a month: `[1st 00:00:00.000, 1st of next month 00:00:00.000)`.
         *
         * The end must be exclusive because the DAO queries use `date < :end` (records) and
         * `date >= :start AND date < :end` (payments). The previous implementation stopped at
         * 23:59:00.000, which silently dropped every record/payment made in the last minute
         * of the month — and dropped it from *both* months.
         */
        fun toCalendarRange(): Pair<Long, Long> {
            val cal = Calendar.getInstance().apply {
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month)
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val start = cal.timeInMillis
            cal.add(Calendar.MONTH, 1)
            return Pair(start, cal.timeInMillis)
        }
    }

    /**
     * Returns a sorted (newest first) list of all months that have delivery records **or**
     * payments. Deriving it from deliveries alone hid months in which the Dodhi received
     * money but delivered nothing (holiday / off month), making those payments unreviewable.
     */
    fun getAvailableMonths(): Flow<List<MonthYear>> {
        return combine(dao.getAllRecords(), dao.getAllPayments()) { records, payments ->
            (records.asSequence().map { it.date } + payments.asSequence().map { it.date })
                .map { date ->
                    val cal = Calendar.getInstance().apply { timeInMillis = date }
                    MonthYear(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH))
                }
                .distinct()
                .sortedDescending()
                .toList()
        }
    }

    data class MonthSummary(
        val monthYear: MonthYear,
        val totalLiters: Double,
        val totalAmount: Double,
        val totalPaid: Double,
        val balance: Double,
        val customerCount: Int,
        val nagaCount: Int
    )

    /** Summary of all deliveries and payments for a specific month */
    fun getMonthSummary(monthYear: MonthYear): Flow<MonthSummary> {
        val (start, end) = monthYear.toCalendarRange()
        return combine(
            dao.getRecordsInPeriod(start, end),
            dao.getPaymentsForCustomerInRange(start, end)
        ) { records, payments ->
            val delivered = records.filter { it.type != "Naga" }
            val nagaCount = records.count { it.type == "Naga" }
            val totalAmount = delivered.sumOf { it.amount }
            val totalPaid = payments.sumOf { it.amount }
            MonthSummary(
                monthYear = monthYear,
                totalLiters = delivered.sumOf { it.quantity },
                totalAmount = totalAmount,
                totalPaid = totalPaid,
                balance = totalAmount - totalPaid,
                customerCount = delivered.map { it.customerId }.distinct().size,
                nagaCount = nagaCount
            )
        }
    }

    /** All records for a customer within a specific month */
    fun getCustomerRecordsForMonth(customerId: Long, monthYear: MonthYear): Flow<List<DeliveryRecord>> {
        val (start, end) = monthYear.toCalendarRange()
        return dao.getRecordsInPeriod(start, end).map { records ->
            records.filter { it.customerId == customerId }
        }
    }

    fun generateParchiText(customerId: Long): Flow<String> {
        return combine(
            getCustomer(customerId),
            getMonthlyBill(customerId),
            getCustomerBalance(customerId)
        ) { customer, totalMonth, currentBalance ->
            if (customer == null) return@combine ""
            
            val totalMonthVal = totalMonth
            val balanceVal = currentBalance
            
            val sdf = SimpleDateFormat("MMMM yyyy", Locale("ur"))
            val month = sdf.format(Date())
            
            """
            *حساب پرچی (Hisaab Parchi)*
            --------------------------
            *گاہک:* ${customer.name}
            *مہینہ:* $month
            
            *اس مہینے کا بل:* ${money(totalMonthVal)} روپے
            *پچھلا بقایا:* ${money(balanceVal - totalMonthVal)} روپے
            *کل واجب الادا:* ${money(balanceVal)} روپے
            --------------------------
            *دودهی ایپ (Dodhi App)*
            """.trimIndent()
        }
    }

    fun getDailyVolumeInRange(): Flow<List<DayVolume>> {
        val start = getStartOfCurrentMonth()
        val end = Calendar.getInstance().timeInMillis
        return dao.getRecordsInPeriod(start, end).map { records ->
            records.groupBy { it.date }
                .map { (date, dailyRecs) ->
                    DayVolume(date, dailyRecs.filter { it.type != "Naga" }.sumOf { it.quantity })
                }.sortedBy { it.date }
        }
    }

    data class DayVolume(val date: Long, val volume: Double)

    fun getCollectionSummary(): Flow<CollectionSummary> {
        val start = getStartOfCurrentMonth()
        val end = Calendar.getInstance().timeInMillis

        return combine(
            customers,
            dao.getRecordsInPeriod(start, end),
            dao.getPaymentsForCustomerInRange(start, end),
        ) { customerList, records, payments ->
            val providerIds = customerList.filter { it.isProvider }.map { it.id }.toSet()

            val consumerRecords = records.filter { it.customerId !in providerIds && it.type != "Naga" }
            val providerRecords = records.filter { it.customerId in providerIds && it.type != "Naga" }

            val sales = consumerRecords.sumOf { it.amount }
            val purchases = providerRecords.sumOf { it.amount }

            val collected = payments.filter { it.customerId !in providerIds }.sumOf { it.amount }
            val paid = payments.filter { it.customerId in providerIds }.sumOf { it.amount }

            val totalLiters = consumerRecords.sumOf { it.quantity }

            // Count off days: a day is "off" only if ALL customers are Naga or no records exist
            val totalCustomerCount = customerList.size
            val recordsByDate = records.groupBy { it.date }
            val nagaCount = if (totalCustomerCount > 0) {
                recordsByDate.count { (_, dayRecords) ->
                    dayRecords.all { it.type == "Naga" }
                }
            } else 0

            val activeCustomerIds = records.filter { it.type != "Naga" }.map { it.customerId }.distinct()
            val activeCustomers = activeCustomerIds.size

            CollectionSummary(
                totalSales = sales,
                cashCollected = collected,
                toCollect = sales - collected,
                totalPurchases = purchases,
                cashPaid = paid,
                toPay = purchases - paid,
                netProfit = sales - purchases,
                totalLiters = totalLiters,
                activeCustomers = activeCustomers,
                nagaCount = nagaCount
            )
        }
    }

    data class CollectionSummary(
        val totalSales: Double,
        val cashCollected: Double,
        val toCollect: Double,
        val totalPurchases: Double,
        val cashPaid: Double,
        val toPay: Double,
        val netProfit: Double,
        val totalLiters: Double,
        val activeCustomers: Int,
        val nagaCount: Int
    )

    /**
     * Start of the current month, at exactly 00:00:00.000.
     *
     * MILLISECOND has to be zeroed explicitly: `Calendar.getInstance()` carries the current
     * millisecond component, and since delivery records are stamped at exactly `…000 ms`,
     * leaving it set excluded **every record on the 1st of the month** from the dashboard
     * sales/collection totals and from the volume chart.
     */
    /**
     * Money amount for text reports: rounded to the nearest rupee so a bill of
     * 1000.99 Rs. is not printed as 1000 (never truncated with `toInt()`).
     */
    private fun money(value: Double): String = kotlin.math.round(value).toLong().toString()

    private fun getStartOfCurrentMonth(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun getRecordsInPeriodAsFlow(start: Long, end: Long): Flow<List<DeliveryRecord>> {
        return dao.getRecordsInPeriod(start, end)
    }

    fun addPayment(customerId: Long, amount: Double, note: String = "") {
        viewModelScope.launch {
            dao.insertPayment(Payment(customerId = customerId, date = System.currentTimeMillis(), amount = amount, note = note))
        }
    }

    fun addMilkSource(name: String, quantity: Double, rate: Double) {
        viewModelScope.launch {
            dao.insertMilkSource(MilkSource(farmerName = name, date = System.currentTimeMillis(), quantity = quantity, rate = rate, totalAmount = quantity * rate))
        }
    }

    fun addCustomer(name: String, rate: Double, quantity: Double, unit: String = "Liter", locality: String = "", isProvider: Boolean = false) {
        viewModelScope.launch {
            dao.insertCustomer(Customer(
                name = name, 
                rate = rate, 
                defaultQuantity = quantity, 
                unit = unit,
                locality = locality,
                isProvider = isProvider
            ))
        }
    }

    fun updateCustomerSettings(customer: Customer, quantity: Double, rate: Double?) {
        viewModelScope.launch {
            // When updating customer settings, we only update the BASE rate.
            // Future records will use this new rate.
            dao.insertCustomer(customer.copy(defaultQuantity = quantity, customRate = rate))
        }
    }

    fun deleteCustomer(customer: Customer) {
        viewModelScope.launch {
            // Also removes the customer's delivery records and payments so they can't be
            // counted as orphans in the global/monthly report totals.
            dao.deleteCustomerWithHistory(customer)
        }
    }

    fun markDelivered(customer: Customer, type: String, quantity: Double) {
        markDeliveredWithDate(customer, type, quantity, _selectedDate.value)
    }

    fun markDeliveredWithDate(customer: Customer, type: String, quantity: Double, calendar: Calendar) {
        viewModelScope.launch {
            val dateCal = (calendar.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val date = dateCal.timeInMillis

            // The read-modify-write below must be atomic: two rapid taps both observed
            // `existing == null` and inserted two rows for the same customer/day, producing a
            // permanent duplicate line item on the customer's ledger. Room serialises
            // transactions on a single thread, so this makes the check-and-insert one unit.
            db.withTransaction {
                // USE PRECISE SINGLE-RECORD QUERY
                val existing = dao.getRecordForCustomerOnDate(customer.id, date)

                var targetQuantity = quantity
                var targetType = type
                var isExtra = false

                if (type == "Extra" && existing != null && existing.type != "Naga") {
                    targetQuantity = existing.quantity + quantity
                    targetType = "Delivered"
                    isExtra = true
                } else if (type == "Naga") {
                    targetQuantity = 0.0
                }

                // RATE HANDLING:
                // We capture the rate AT THE TIME of the record.
                // If the Dodhi changes his global rate tomorrow, old records remain unaffected
                // because their amount is already pre-calculated and stored.
                val targetRate = if (existing != null && existing.rate > 0) {
                    existing.rate
                } else {
                    customer.customRate ?: customer.rate
                }

                val record = DeliveryRecord(
                    id = existing?.id ?: 0,
                    customerId = customer.id,
                    date = date,
                    quantity = targetQuantity,
                    type = targetType,
                    isExtra = isExtra,
                    amount = targetQuantity * targetRate,
                    rate = targetRate
                )
                dao.insertRecord(record)
            }
        }
    }

    fun exportToCsv(context: Context) {
        // Removed — superseded by JSON backup/restore
    }

    fun exportDataBackup(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                db.forceCheckpoint()

                // Read all four tables inside one transaction: a record written between two
                // independent reads would be exported without its customer, and the resulting
                // file would be rejected by validate() the next time it is restored.
                val backupData = db.withTransaction {
                    BackupData(
                        customers = dao.getAllCustomersSync(),
                        transactions = dao.getAllRecordsSync(),
                        payments = dao.getAllPaymentsSync(),
                        milkSources = dao.getAllMilkSourcesSync(),
                        timestamp = System.currentTimeMillis(),
                        version = BackupData.CURRENT_VERSION
                    )
                }

                if (backupData.customers.isNullOrEmpty()) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "No data to export", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                // A backup must survive cache clean-up, so it lives in filesDir (not cacheDir).
                val backupDir = File(context.filesDir, "backups")
                if (!backupDir.exists()) backupDir.mkdirs()

                // Keep the most recent backups only
                backupDir.listFiles()?.filter { it.name.startsWith("dodhi_backup_") && it.name.endsWith(".json") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(KEEP_BACKUP_COPIES)
                    ?.forEach { it.delete() }

                val gson = GsonBuilder().setPrettyPrinting().create()
                val jsonString = gson.toJson(backupData)

                val backupFile = File(backupDir, "dodhi_backup_${System.currentTimeMillis()}.json")
                backupFile.writeText(jsonString)

                val uri = FileProvider.getUriForFile(
                    context.applicationContext,
                    "${context.packageName}.fileprovider",
                    backupFile
                )

                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(intent, "Export Data Backup")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Export failed: ${e.localizedMessage}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun previewImportBackup(context: Context, uri: Uri, onResult: (BackupData?, String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Check the size BEFORE reading the file into memory: `readText()` on an
                // arbitrary user-picked file could otherwise OOM (and OutOfMemoryError is an
                // Error, not an Exception, so it escaped the catch block below).
                val declaredSize = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                if (declaredSize > MAX_BACKUP_BYTES) {
                    withContext(Dispatchers.Main) { onResult(null, "Backup file too large") }
                    return@launch
                }

                val inputStream = context.contentResolver.openInputStream(uri)
                if (inputStream == null) {
                    withContext(Dispatchers.Main) { onResult(null, "Unable to open backup file") }
                    return@launch
                }

                val jsonString = inputStream.bufferedReader().use { reader ->
                    val sb = StringBuilder()
                    val buf = CharArray(8 * 1024)
                    var read: Int
                    while (reader.read(buf).also { read = it } != -1) {
                        sb.append(buf, 0, read)
                        if (sb.length > MAX_BACKUP_BYTES) {
                            withContext(Dispatchers.Main) { onResult(null, "Backup file too large") }
                            return@launch
                        }
                    }
                    sb.toString()
                }

                val gson = GsonBuilder().create()
                val backupData = try {
                    gson.fromJson(jsonString, BackupData::class.java)
                } catch (e: Throwable) {
                    null
                }

                if (backupData == null) {
                    withContext(Dispatchers.Main) { onResult(null, "Unable to read backup file — it may be corrupted") }
                    return@launch
                }

                if (backupData.isFromNewerAppVersion()) {
                    withContext(Dispatchers.Main) {
                        onResult(null, "This backup was made by a newer version of the app. Please update first.")
                    }
                    return@launch
                }

                val error = backupData.validate()
                if (error != null) {
                    withContext(Dispatchers.Main) { onResult(null, error) }
                    return@launch
                }

                withContext(Dispatchers.Main) { onResult(backupData, null) }
            } catch (e: Throwable) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { onResult(null, "Error reading backup: ${e.localizedMessage ?: "unknown error"}") }
            }
        }
    }

    fun executeImportBackup(context: Context, backupData: BackupData, onSuccess: () -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Defensive: this is the only function that can wipe the database, so it must
                // not trust a caller that skipped the preview step.
                val validationError = backupData.validate()
                if (validationError != null) {
                    withContext(Dispatchers.Main) { onError(validationError) }
                    return@launch
                }

                // NOTE: ids are intentionally **not** reset here. `importBackup()` clears all
                // four tables first (same transaction), so the original primary keys can be
                // reused as-is and every record keeps pointing at its real customer.
                // Resetting ids previously orphaned all records (customerId = 0), which made
                // every restored customer show a zero balance with no history.
                val customersList = backupData.customers ?: emptyList()
                val recordsList = backupData.transactions ?: emptyList()
                val paymentsList = backupData.payments ?: emptyList()
                val milkSourcesList = backupData.milkSources ?: emptyList()

                if (customersList.isEmpty()) {
                    withContext(Dispatchers.Main) { onError("No customers found in backup") }
                    return@launch
                }

                dao.importBackup(
                    customersList = customersList,
                    recordsList = recordsList,
                    paymentsList = paymentsList,
                    milkSourcesList = milkSourcesList
                )

                // Integrity check: never report success while records point at a customer
                // that does not exist (this is exactly what the old id-resetting code did).
                val importedCustomerIds = customersList.map { it.id }.toSet()
                val orphaned = recordsList.count { it.customerId !in importedCustomerIds } +
                    paymentsList.count { it.customerId !in importedCustomerIds }
                if (orphaned > 0) {
                    throw IllegalStateException("$orphaned records could not be linked to a customer")
                }

                db.forceCheckpoint()

                withContext(Dispatchers.Main) { onSuccess() }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    onError("Import failed: ${e.localizedMessage ?: "Unknown error"}")
                }
            }
        }
    }

    fun sharePdfReport(context: Context, customer: Customer, isUrdu: Boolean) {
        viewModelScope.launch {
            try {
                // Rendering + writing the PDF is disk-bound; do it off the main thread so it
                // can't jank the UI or trigger an ANR on a long statement.
                val file = withContext(Dispatchers.IO) {
                    val allRecords = dao.getRecordsForCustomerSync(customer.id)
                    val allPayments = dao.getPaymentsForCustomerSync(customer.id)
                    val month = Calendar.getInstance()
                    val monthStart = getStartOfCurrentMonth()

                    // Balance carried forward: everything settled BEFORE this month.
                    val previousBalance =
                        allRecords.filter { it.date < monthStart }.sumOf { it.amount } -
                            allPayments.filter { it.date < monthStart }.sumOf { it.amount }

                    PdfManager(context).generateCustomerReport(
                        milkmanName = milkmanName.value,
                        customer = customer,
                        records = allRecords,
                        payments = allPayments,
                        month = month,
                        isUrdu = isUrdu,
                        previousBalance = previousBalance
                    )
                }

                shareGeneratedPdf(context, file, isUrdu)
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    toast(context, if (isUrdu) "رپورٹ بنانے میں مسئلہ ہوگیا" else "Couldn't generate report")
                }
            }
        }
    }

    /** Shares a generated PDF, or tells the user why it could not be shared. */
    private suspend fun shareGeneratedPdf(context: Context, file: File?, isUrdu: Boolean) {
        if (file == null) {
            withContext(Dispatchers.Main) {
                toast(context, if (isUrdu) "رپورٹ بنانے میں مسئلہ ہوگیا" else "Couldn't generate report")
            }
            return
        }
        try {
            val uri: Uri = FileProvider.getUriForFile(
                context.applicationContext,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, if (isUrdu) "رپورٹ شیئر کریں" else "Share Report")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: Exception) {
            e.printStackTrace()
            withContext(Dispatchers.Main) {
                toast(context, if (isUrdu) "شیئر نہیں ہو سکا" else "Couldn't share the report")
            }
        }
    }

    private fun toast(context: Context, message: String) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
    }

    fun shareTextReport(context: Context, customer: Customer, isUrdu: Boolean) {
        viewModelScope.launch {
            val records = dao.getRecordsForCustomerSync(customer.id)
            val payments = dao.getPaymentsForCustomerSync(customer.id)
            val month = Calendar.getInstance()
            
            val reportTitle = if (isUrdu) "\n*ماہانہ ہساب - ${customer.name}*\n" else "\n*Monthly Ledger - ${customer.name}*\n"
            val sb = StringBuilder(reportTitle)
            
            val dateFormat = SimpleDateFormat("dd/MM")
            records.filter { isSameMonth(it.date, month) }.forEach {
                val label = when(it.type) {
                    "Delivered" -> if (isUrdu) "ڈیلیوری" else "Delivered"
                    "Extra" -> if (isUrdu) "اضافی" else "Extra"
                    else -> it.type
                }
                sb.append("${dateFormat.format(Date(it.date))}: $label - ${it.quantity}L - ${it.amount} Rs.\n")
            }
            
            payments.filter { isSameMonth(it.date, month) }.forEach {
                val label = if (isUrdu) "رقم وصولی" else "Payment"
                sb.append("${dateFormat.format(Date(it.date))}: $label - ${it.amount} Rs.\n")
            }
            
            val currentRecords = records.filter { isSameMonth(it.date, month) }
            val currentPayments = payments.filter { isSameMonth(it.date, month) }
            val totalBill = currentRecords.sumOf { it.amount }
            val totalPaid = currentPayments.sumOf { it.amount }
            val currentNet = totalBill - totalPaid
            
            val totalBalance = records.sumOf { it.amount } - payments.sumOf { it.amount }
            val previousBalance = totalBalance - currentNet
            
            sb.append("\n------------------\n")
            if (previousBalance != 0.0) {
                sb.append(if (isUrdu) "*پچھلا بقایا:* ${money(previousBalance)} Rs.\n" else "*Prev. Balance:* ${money(previousBalance)} Rs.\n")
            }
            sb.append(if (isUrdu) "*اس مہینے کا بل:* ${money(totalBill)} Rs.\n" else "*Monthly Bill:* ${money(totalBill)} Rs.\n")
            sb.append(if (isUrdu) "*ادائیگی:* ${money(totalPaid)} Rs.\n" else "*Monthly Paid:* ${money(totalPaid)} Rs.\n")
            sb.append(if (isUrdu) "*کل واجب الادا:* ${money(totalBalance)} Rs.\n" else "*Total Payable:* ${money(totalBalance)} Rs.\n")

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, sb.toString())
            }
            val chooser = Intent.createChooser(intent, if (isUrdu) "ہساب شیئر کریں" else "Share Ledger")
            // Every other share path in this class sets this flag; without it a share from a
            // non-Activity context throws AndroidRuntimeException.
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        }
    }

    fun shareTextReportViaWhatsApp(context: Context, customer: Customer, isUrdu: Boolean) {
        viewModelScope.launch {
            val records = dao.getRecordsForCustomerSync(customer.id)
            val payments = dao.getPaymentsForCustomerSync(customer.id)
            val month = Calendar.getInstance()
            
            val reportTitle = if (isUrdu) "\n*ماہانہ ہساب - ${customer.name}*\n" else "\n*Monthly Ledger - ${customer.name}*\n"
            val sb = java.lang.StringBuilder(reportTitle)
            
            val dateFormat = SimpleDateFormat("dd/MM")
            records.filter { isSameMonth(it.date, month) }.forEach {
                val label = when(it.type) {
                    "Delivered" -> if (isUrdu) "ڈیلیوری" else "Delivered"
                    "Extra" -> if (isUrdu) "اضافی" else "Extra"
                    else -> it.type
                }
                sb.append("${dateFormat.format(Date(it.date))}: $label - ${it.quantity}L - ${it.amount} Rs.\n")
            }
            
            payments.filter { isSameMonth(it.date, month) }.forEach {
                val label = if (isUrdu) "رقم وصولی" else "Payment"
                sb.append("${dateFormat.format(Date(it.date))}: $label - ${it.amount} Rs.\n")
            }
            
            val currentRecords = records.filter { isSameMonth(it.date, month) }
            val currentPayments = payments.filter { isSameMonth(it.date, month) }
            val totalBill = currentRecords.sumOf { it.amount }
            val totalPaid = currentPayments.sumOf { it.amount }
            val currentNet = totalBill - totalPaid
            
            val totalBalance = records.sumOf { it.amount } - payments.sumOf { it.amount }
            val previousBalance = totalBalance - currentNet
            
            sb.append("\n------------------\n")
            if (previousBalance != 0.0) {
                sb.append(if (isUrdu) "*پچھلا بقایا:* ${money(previousBalance)} Rs.\n" else "*Prev. Balance:* ${money(previousBalance)} Rs.\n")
            }
            sb.append(if (isUrdu) "*اس مہینے کا بل:* ${money(totalBill)} Rs.\n" else "*Monthly Bill:* ${money(totalBill)} Rs.\n")
            sb.append(if (isUrdu) "*ادائیگی:* ${money(totalPaid)} Rs.\n" else "*Monthly Paid:* ${money(totalPaid)} Rs.\n")
            sb.append(if (isUrdu) "*کل واجب الادا:* ${money(totalBalance)} Rs.\n" else "*Total Payable:* ${money(totalBalance)} Rs.\n")

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, sb.toString())
                setPackage("com.whatsapp")
            }
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                val generalIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, sb.toString())
                }
                val chooser = Intent.createChooser(generalIntent, if (isUrdu) "ہساب شیئر کریں" else "Share Ledger")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            }
        }
    }

    private fun isSameMonth(date1: Long, cal2: Calendar): Boolean {
        val cal1 = Calendar.getInstance().apply { timeInMillis = date1 }
        return cal1.get(Calendar.YEAR) == cal2.get(Calendar.YEAR) &&
               cal1.get(Calendar.MONTH) == cal2.get(Calendar.MONTH)
    }

    /** Generate and share a PDF report for a single customer for a specific month */
    fun sharePdfForMonth(context: Context, customer: Customer, monthYear: MonthYear, isUrdu: Boolean) {
        viewModelScope.launch {
            try {
                val (start, end) = monthYear.toCalendarRange()
                val file = withContext(Dispatchers.IO) {
                    val allRecords = dao.getRecordsForCustomerSync(customer.id)
                    val allPayments = dao.getPaymentsForCustomerSync(customer.id)

                    val records = allRecords.filter { it.date >= start && it.date < end }
                    val payments = allPayments.filter { it.date >= start && it.date < end }

                    // The carried-forward balance must only include the months BEFORE this one.
                    // Using the all-time balance made historical statements show "Prev. Balance"
                    // as the customer's *current* balance and "Total Payable" as the all-time
                    // balance — a wrong financial document.
                    val previousBalance =
                        allRecords.filter { it.date < start }.sumOf { it.amount } -
                            allPayments.filter { it.date < start }.sumOf { it.amount }

                    val cal = Calendar.getInstance().apply {
                        set(Calendar.YEAR, monthYear.year)
                        set(Calendar.MONTH, monthYear.month)
                        set(Calendar.DAY_OF_MONTH, 1)
                    }

                    PdfManager(context).generateCustomerReport(
                        milkmanName = milkmanName.value,
                        customer = customer,
                        records = records,
                        payments = payments,
                        month = cal,
                        isUrdu = isUrdu,
                        previousBalance = previousBalance
                    )
                }

                shareGeneratedPdf(context, file, isUrdu)
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    toast(context, if (isUrdu) "رپورٹ بنانے میں مسئلہ ہوگیا" else "Couldn't generate report")
                }
            }
        }
    }

    /** Generate and share a text summary for all customers for a specific month */
    fun shareAllCustomersReportForMonth(context: Context, monthYear: MonthYear) {
        viewModelScope.launch {
            try {
                val (start, end) = monthYear.toCalendarRange()
                val allCustomers = dao.getAllCustomers().first()
                val records = dao.getRecordsInPeriod(start, end).first()
                val payments = dao.getPaymentsForCustomerInRange(start, end).first()
                val sdf = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
                val cal = Calendar.getInstance().apply {
                    set(Calendar.YEAR, monthYear.year)
                    set(Calendar.MONTH, monthYear.month)
                    set(Calendar.DAY_OF_MONTH, 1)
                }
                val monthLabel = sdf.format(cal.time)
                val sb = StringBuilder("*Dodhi Report — $monthLabel*\n")
                sb.append("=".repeat(30) + "\n\n")

                // Totals are accumulated from exactly the rows printed below, so the summary
                // always adds up to the list above it (previously a customer with only a
                // payment was skipped in the list but still counted in the total).
                var totalBill = 0.0
                var totalPaid = 0.0
                allCustomers.forEach { customer ->
                    val custRecords = records.filter { it.customerId == customer.id && it.type != "Naga" }
                    val custPayments = payments.filter { it.customerId == customer.id }
                    if (custRecords.isEmpty() && custPayments.isEmpty()) return@forEach
                    val bill = custRecords.sumOf { it.amount }
                    val paid = custPayments.sumOf { it.amount }
                    val liters = custRecords.sumOf { it.quantity }
                    totalBill += bill
                    totalPaid += paid
                    sb.append("👤 *${customer.name}*\n")
                    sb.append("   ${liters} L  •  Bill: ${money(bill)} Rs.  •  Paid: ${money(paid)} Rs.  •  Due: ${money(bill - paid)} Rs.\n\n")
                }
                sb.append("=".repeat(30) + "\n")
                sb.append("*Total Bill: ${money(totalBill)} Rs.*\n")
                sb.append("*Total Collected: ${money(totalPaid)} Rs.*\n")
                sb.append("*Outstanding: ${money(totalBill - totalPaid)} Rs.*\n")
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, sb.toString())
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(Intent.createChooser(intent, "Share Monthly Report"))
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    toast(context, "Couldn't build the monthly report")
                }
            }
        }
    }
}
