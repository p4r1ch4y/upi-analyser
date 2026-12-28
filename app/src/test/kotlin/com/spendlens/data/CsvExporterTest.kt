package com.spendlens.data

import android.content.Context
import android.net.Uri
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.spendlens.core.database.SpendLensDatabase
import com.spendlens.core.model.Direction
import com.spendlens.core.model.RawTxn
import com.spendlens.core.model.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import java.io.ByteArrayOutputStream
import java.time.ZoneId

/**
 * The real exporter against a real in-memory SQLite database, writing to a
 * stream the test holds. All payment data here is invented.
 */
@RunWith(CsvExporterTest.HostSqliteRunner::class)
@Config(sdk = [34])
class CsvExporterTest {

    /**
     * Keeps the SQLite JDBC driver out of Robolectric's class loader. Loaded in
     * there it gets registered with `DriverManager` for the whole test JVM, and
     * the plain JVM database tests that run afterwards find no usable driver.
     */
    class HostSqliteRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
        override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
            InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
                .doNotAcquirePackage("org.sqlite.")
                .build()
    }

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var repository: TransactionRepository
    private lateinit var ingestor: TransactionIngestor
    private lateinit var exporter: CsvExporter
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private var clock = 1_000L
    private var exports = 0
    private val t0 = 1_700_000_000_000L
    private val hour = 3_600_000L

    private val header = listOf(
        "Date", "Time", "Description", "Amount", "Currency", "Direction",
        "Channel", "VPA", "Reference", "Tags",
        "Your share", "Total paid", "Note", "Source message", "Status"
    )

    @Before
    fun setUp() {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        SpendLensDatabase.Schema.create(driver)
        val database = SpendLensDatabase(driver)
        repository = TransactionRepository(database, Dispatchers.Unconfined)
        ingestor = TransactionIngestor(repository, now = { clock++ })
        exporter = CsvExporter(
            context,
            repository,
            SplitAndTagRepository(database, Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            zone = ZoneId.of("Asia/Kolkata")
        )
    }

    @After
    fun tearDown() {
        driver.close()
    }

    /** Stores one payment, hours apart from the others so none fuse, and returns its id. */
    private suspend fun store(
        index: Int,
        failed: Boolean = false,
        body: String = "Rs.20 paid to payee$index@upi"
    ): String {
        val raw = RawTxn(
            source = Source.NOTIFICATION,
            observedAt = t0 + index * 6 * hour,
            occurredAt = t0 + index * 6 * hour,
            amountMinor = 2_000L + index,
            currency = "INR",
            direction = Direction.DEBIT,
            counterpartyVpa = "payee$index@upi",
            counterpartyNameRaw = null,
            rrn = null,
            accountTail = null,
            channel = null,
            instrument = null,
            templateId = null,
            bodyHash = "h-$index",
            sourceBody = body,
            sourceOrigin = "com.phonepe.app",
            failed = failed
        )
        return (ingestor.ingest(raw) as TransactionIngestor.Result.Inserted).txn.id.value
    }

    private suspend fun export(includeSourceMessages: Boolean = false): String {
        val uri = Uri.parse("content://com.spendlens.test/export-${exports++}.csv")
        val stream = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(uri, stream)
        exporter.export(uri, includeSourceMessages = includeSourceMessages)
        return stream.toString("UTF-8")
    }

    /**
     * Splits into records and cells, keeping line breaks inside quotes. Fails if
     * the last record is not terminated.
     */
    private fun records(csv: String): List<List<String>> {
        val records = mutableListOf<List<String>>()
        var cells = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < csv.length) {
            val c = csv[i]
            when {
                quoted && c == '"' && csv.getOrNull(i + 1) == '"' -> {
                    cell.append('"')
                    i++
                }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> {
                    cells.add(cell.toString())
                    cell.clear()
                }
                !quoted && c == '\n' -> {
                    cells.add(cell.toString().removeSuffix("\r"))
                    cell.clear()
                    records.add(cells)
                    cells = mutableListOf()
                }
                else -> cell.append(c)
            }
            i++
        }
        assertTrue("last record has no line break", cells.isEmpty() && cell.isEmpty())
        return records
    }

    /** Status of each data row, oldest first. */
    private suspend fun statuses(): List<String> = records(export()).drop(1).map { it.last() }

    @Test
    fun `header ends with Status after the existing columns`() = runTest {
        assertEquals(listOf(header), records(export()))
    }

    @Test
    fun `an ordinary payment has a blank status`() = runTest {
        store(0)

        assertEquals(listOf(""), statuses())
    }

    @Test
    fun `a failed payment says Failed`() = runTest {
        store(0, failed = true)

        assertEquals(listOf("Failed"), statuses())
    }

    @Test
    fun `a duplicate says Duplicate`() = runTest {
        store(0)
        repository.setDuplicate(store(1), true)

        assertEquals(listOf("", "Duplicate"), statuses())
    }

    @Test
    fun `a failed duplicate says Failed`() = runTest {
        repository.setDuplicate(store(0, failed = true), true)

        assertEquals(listOf("Failed"), statuses())
    }

    @Test
    fun `a duplicate the user counted again is blank`() = runTest {
        val id = store(0)
        repository.setDuplicate(id, true)
        assertEquals(listOf("Duplicate"), statuses())

        repository.setDuplicate(id, false)

        assertEquals(listOf(""), statuses())
    }

    @Test
    fun `every record is terminated and has 15 cells, with and without source messages`() = runTest {
        val body = "Paid Rs.20, \"chai\"\nRef 000000000000"
        store(0, body = body)
        store(1, failed = true)
        repository.setDuplicate(store(2), true)

        for (includeSourceMessages in listOf(false, true)) {
            val records = records(export(includeSourceMessages))

            assertEquals(4, records.size)
            records.forEach { assertEquals("cells in $it", 15, it.size) }
            assertEquals(listOf("Status", "", "Failed", "Duplicate"), records.map { it.last() })
            assertEquals(if (includeSourceMessages) body else "", records[1][13])
        }
    }
}
