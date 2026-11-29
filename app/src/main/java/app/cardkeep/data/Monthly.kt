package app.cardkeep.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.YearMonth

/**
 * Something you do every month that isn't a card bill: money to family, a top-up to the account an SIP
 * debits from, rent. Each month starts unticked; ticking it logs a [MonthlyDone] for that month.
 */
@Entity(tableName = "monthly_items")
data class MonthlyItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** The usual amount; 0 when it varies. */
    val amountPaise: Long = 0,
    /** Day of the month it's due by (clamped to the month's length); [END_OF_MONTH] for the last day. */
    val dueDay: Int = END_OF_MONTH,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun dueDate(month: YearMonth): LocalDate =
        if (dueDay == END_OF_MONTH) month.atEndOfMonth() else month.atDay(dueDay.coerceIn(1, month.lengthOfMonth()))

    /** Created after [month] ended: it didn't exist yet, so it isn't listed there. */
    fun existedIn(month: YearMonth): Boolean =
        !java.time.Instant.ofEpochMilli(createdAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate().isAfter(month.atEndOfMonth())

    companion object {
        const val END_OF_MONTH = 0
    }
}

/** [item] was done for [month] ([monthKey]: year * 100 + month, e.g. 202611). */
@Entity(
    tableName = "monthly_done",
    primaryKeys = ["itemId", "month"],
    foreignKeys = [ForeignKey(MonthlyItem::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId")],
)
data class MonthlyDone(
    val itemId: Long,
    val month: Int,
    val doneOnEpochDay: Long,
    val amountPaise: Long,
)

fun monthKey(m: YearMonth) = m.year * 100 + m.monthValue

@Dao
interface MonthlyDao {
    @Query("SELECT * FROM monthly_items ORDER BY id")
    fun observeItems(): Flow<List<MonthlyItem>>

    @Query("SELECT * FROM monthly_done")
    fun observeDone(): Flow<List<MonthlyDone>>

    @Insert suspend fun insert(item: MonthlyItem): Long
    @Update suspend fun update(item: MonthlyItem)
    @Query("DELETE FROM monthly_items WHERE id = :id") suspend fun delete(id: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun markDone(d: MonthlyDone)
    @Query("DELETE FROM monthly_done WHERE itemId = :itemId AND month = :month") suspend fun unmarkDone(itemId: Long, month: Int)

    // Backup and restore.
    @Query("SELECT * FROM monthly_items") suspend fun items(): List<MonthlyItem>
    @Query("SELECT * FROM monthly_done") suspend fun done(): List<MonthlyDone>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putItems(v: List<MonthlyItem>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDone(v: List<MonthlyDone>)
    @Query("DELETE FROM monthly_done") suspend fun clearDone()
    @Query("DELETE FROM monthly_items") suspend fun clearItems()
}
