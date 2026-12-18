package com.dodhi.data.dao

import androidx.room.*
import com.dodhi.data.model.Customer
import com.dodhi.data.model.DeliveryRecord
import com.dodhi.data.model.Payment
import com.dodhi.data.model.MilkSource
import kotlinx.coroutines.flow.Flow

@Dao
interface DodhiDao {
    @Query("SELECT * FROM customers")
    fun getAllCustomers(): Flow<List<Customer>>

    @Query("SELECT * FROM customers WHERE id = :id")
    fun getCustomerById(id: Long): Flow<Customer?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCustomer(customer: Customer)

    @Delete
    suspend fun deleteCustomer(customer: Customer)

    @Query("DELETE FROM delivery_records WHERE customerId = :customerId")
    suspend fun deleteRecordsForCustomer(customerId: Long)

    @Query("DELETE FROM payments WHERE customerId = :customerId")
    suspend fun deletePaymentsForCustomer(customerId: Long)

    /**
     * Deletes a customer **together with their delivery records and payments**.
     *
     * The entities have no foreign keys, so a plain `deleteCustomer()` left orphaned rows
     * behind: they were still summed by `getMonthSummary`, `getCollectionSummary` and the
     * exported reports, so totals no longer matched the (now shorter) customer list. For a
     * provider it was worse — `providerIds` is derived from the surviving customers, so the
     * orphaned purchase rows were re-counted as *sales*, corrupting net profit.
     */
    @Transaction
    suspend fun deleteCustomerWithHistory(customer: Customer) {
        deleteRecordsForCustomer(customer.id)
        deletePaymentsForCustomer(customer.id)
        deleteCustomer(customer)
    }

    @Query("SELECT * FROM delivery_records WHERE customerId = :customerId ORDER BY date DESC")
    fun getRecordsForCustomer(customerId: Long): Flow<List<DeliveryRecord>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRecord(record: DeliveryRecord)

    @Query("SELECT * FROM delivery_records WHERE date >= :start AND date < :end")
    fun getRecordsInPeriod(start: Long, end: Long): Flow<List<DeliveryRecord>>

    @Query("SELECT * FROM delivery_records WHERE customerId = :customerId AND date = :date ORDER BY id DESC LIMIT 1")
    suspend fun getRecordForCustomerOnDate(customerId: Long, date: Long): DeliveryRecord?

    // Payments
    @Query("SELECT * FROM payments WHERE customerId = :customerId ORDER BY date DESC")
    fun getPaymentsForCustomer(customerId: Long): Flow<List<Payment>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPayment(payment: Payment)

    // Milk Sources
    @Query("SELECT * FROM milk_sources ORDER BY date DESC")
    fun getAllMilkSources(): Flow<List<MilkSource>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMilkSource(source: MilkSource)
    @Query("SELECT * FROM payments WHERE date >= :start AND date < :end")
    fun getPaymentsForCustomerInRange(start: Long, end: Long): Flow<List<Payment>>

    @Query("SELECT * FROM milk_sources WHERE date BETWEEN :start AND :end")
    fun getMilkSourcesInPeriod(start: Long, end: Long): Flow<List<MilkSource>>
    @Query("SELECT * FROM delivery_records WHERE customerId = :customerId")
    suspend fun getRecordsForCustomerSync(customerId: Long): List<DeliveryRecord>

    @Query("SELECT * FROM payments WHERE customerId = :customerId")
    suspend fun getPaymentsForCustomerSync(customerId: Long): List<Payment>

    @Query("SELECT * FROM delivery_records ORDER BY date DESC")
    fun getAllRecords(): Flow<List<DeliveryRecord>>

    @Query("SELECT * FROM payments")
    fun getAllPayments(): Flow<List<Payment>>

    @Query("SELECT * FROM customers")
    suspend fun getAllCustomersSync(): List<Customer>

    @Query("SELECT * FROM delivery_records")
    suspend fun getAllRecordsSync(): List<DeliveryRecord>

    @Query("SELECT * FROM payments")
    suspend fun getAllPaymentsSync(): List<Payment>

    @Query("SELECT * FROM milk_sources")
    suspend fun getAllMilkSourcesSync(): List<MilkSource>

    @Query("DELETE FROM customers")
    suspend fun clearCustomers()

    @Query("DELETE FROM delivery_records")
    suspend fun clearRecords()

    @Query("DELETE FROM payments")
    suspend fun clearPayments()

    @Query("DELETE FROM milk_sources")
    suspend fun clearMilkSources()

    @Transaction
    suspend fun importBackup(
        customersList: List<Customer>,
        recordsList: List<DeliveryRecord>,
        paymentsList: List<Payment>,
        milkSourcesList: List<MilkSource>
    ) {
        // Wipe and replace — caller must validate data first
        clearCustomers()
        clearRecords()
        clearPayments()
        clearMilkSources()

        customersList.forEach { insertCustomer(it) }
        recordsList.forEach { insertRecord(it) }
        paymentsList.forEach { insertPayment(it) }
        milkSourcesList.forEach { insertMilkSource(it) }
    }
}
