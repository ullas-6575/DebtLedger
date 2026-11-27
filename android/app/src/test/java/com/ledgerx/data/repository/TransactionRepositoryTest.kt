package com.ledgerx.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.ledgerx.data.LedgerDatabase
import com.ledgerx.data.migration.Migration2to3
import com.ledgerx.data.migration.Migration1to2
import com.ledgerx.data.migration.Migration3to4
import com.ledgerx.data.entities.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class TransactionRepositoryTest {
    private lateinit var db: LedgerDatabase
    private lateinit var repo: TransactionRepository
    private val owner="11111111-1111-1111-1111-111111111111"
    @Before fun setup() {
        db=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(),LedgerDatabase::class.java).allowMainThreadQueries().build()
        repo=TransactionRepository(db,owner)
    }
    @After fun close() { db.close() }
    @Test fun privateLoansUseAllFundsAndNormalizeNames()=runBlocking {
        repo.initialize()
        repo.add("INCOME",10000,"CASH",null,categoryKey(owner,"other"),"")
        repo.addPrivate("LEND",6000,"CASH","  Rahim   Ali ","Lunch")
        repo.addPrivate("RECEIVE_REPAYMENT",2000,"BANK","rahim ali","")
        assertEquals(setOf("Rahim Ali"),repo.legacy().map { it.person }.toSet())
        assertEquals(4000L,com.ledgerx.domain.Ledger.summarize(repo.legacy()).people["Rahim Ali"])
        assertEquals(4000L,balances(repo.current(),repo.legacy(),owner)["CASH"])
        assertEquals(2000L,balances(repo.current(),repo.legacy(),owner)["BANK"])
        assertTrue(db.loanDao().all().isEmpty())
        assertEquals(2,db.syncQueueDao().all().count { it.entityType=="PRIVATE_MOVEMENT" })
        try { repo.addPrivate("RECEIVE_REPAYMENT",4001,"CASH","Rahim Ali",""); fail("Overpayment must fail") } catch(_:IllegalArgumentException) { }
        try { repo.addPrivate("LEND",4001,"CASH","Someone",""); fail("Insufficient funds must fail") } catch(_:IllegalArgumentException) { }
        try { repo.addPrivate("BORROW",100,"CASH","  ",""); fail("Name required") } catch(_:IllegalArgumentException) { }
        assertEquals(2,repo.legacy().size)
    }
    @Test fun privateBorrowingCanBeRepaidFromAnotherAccount()=runBlocking {
        repo.initialize()
        repo.add("INCOME",500,"BANK",null,categoryKey(owner,"other"),"")
        repo.addPrivate("BORROW",1000,"CASH","Friend","")
        repo.addPrivate("PAY_REPAYMENT",500,"BANK","Friend","")
        assertEquals(-500L,com.ledgerx.domain.Ledger.summarize(repo.legacy()).people["Friend"])
        assertEquals(0L,balances(repo.current(),repo.legacy(),owner)["BANK"])
    }
    @Test fun undoQueuesOnceAndWaitsForAuthoritativeSnapshot()=runBlocking {
        repo.initialize()
        repo.add("INCOME",1000,"CASH",null,categoryKey(owner,"other"),"")
        val t=db.transactionDao().all().single()
        repo.undo("TRANSACTION",t.id);repo.undo("TRANSACTION",t.id)
        assertEquals(1,db.syncQueueDao().all().count { it.action=="UNDO" })
        assertEquals(1000L,balances(repo.current())["CASH"])
        repo.merge(LedgerSnapshot(deletions=listOf(DeletionEntity(t.id,owner,System.currentTimeMillis()))))
        assertTrue(db.transactionDao().all().isEmpty())
        assertFalse(db.syncQueueDao().all().any { it.entityId==t.id })
    }
    @Test fun privateUndoTombstoneSurvivesStaleBackup()=runBlocking {
        repo.initialize();repo.addPrivate("BORROW",1000,"CASH","Friend","")
        val movement=repo.legacy().single()
        repo.undo("PRIVATE_MOVEMENT",movement.id)
        val remote=LedgerSnapshot(deletions=listOf(DeletionEntity(movement.id,owner,System.currentTimeMillis())))
        repo.merge(remote)
        repo.importLegacy(listOf(movement))
        assertTrue(repo.legacy().isEmpty())
        repo.merge(remote)
        assertTrue(repo.legacy().isEmpty())
        assertFalse(db.syncQueueDao().all().any { it.entityId==movement.id })
    }
    @Test fun lenderRepaymentIsDirectAndUsesFreshRemainingBalance()=runBlocking {
        val loan=LoanEntity("loan",owner,"other",1000,"BDT","","ACTIVE",owner,"CASH","CASH",0,1,1,null,null,null,"NOT_REQUIRED","SYNCED",1,null)
        db.loanDao().put(loan.copy(repaidMinor=400,status="PARTIALLY_REPAID"))
        val loans=LoanRepository(repo)
        try { loans.event(loan,601,false); fail("Stale loan cannot overpay") } catch(_:IllegalArgumentException) { }
        loans.event(loan,500,false)
        assertEquals("RECORD",db.syncQueueDao().all().single().action)
        try { loans.event(loan,101,false); fail("Pending receipts reserve remaining amount") } catch(_:IllegalArgumentException) { }
        assertEquals(400L,db.loanDao().all().single().repaidMinor)
    }
    @Test fun borrowerRepaymentStillRequiresApproval()=runBlocking {
        val loan=LoanEntity("loan","other",owner,1000,"BDT","","ACTIVE",owner,"CASH","CASH",0,1,1,null,null,null,"NOT_REQUIRED","SYNCED",1,null)
        db.loanDao().put(loan)
        LoanRepository(repo).event(loan,500,false)
        assertEquals("PROPOSE",db.syncQueueDao().all().single().action)
    }
    private fun oldRow()=TransactionEntity(UUID.randomUUID().toString(),owner,"INCOME",12345,"BANK",null,categoryKey(owner,"other"),"private detail",1600000000000,"PENDING","ACTIVE",null,null,null,1,1600000000000,1600000000000)
    @Test fun compactionIsIdempotentAndUnsyncedDetailsSurvive()=runBlocking {
        repo.initialize()
        val t=oldRow(); db.transactionDao().put(t)
        repo.compact(1791500000000)
        val first=repo.current()
        assertEquals(12345L,balances(first).getValue("BANK"))
        val deadline=first.transactions.single().deleteAfter
        repo.compact(1791500000000+TRASH_RETENTION_MS+1)
        val second=repo.current()
        assertEquals(1,second.summaries.single().transactionCount)
        assertEquals(deadline,second.transactions.single().deleteAfter)
        assertEquals("PENDING",second.transactions.single().syncStatus)
    }
    @Test fun syncedTrashExpiresWithoutChangingTotals()=runBlocking {
        repo.initialize(); db.transactionDao().put(oldRow()); repo.compact(1791500000000)
        val t=db.transactionDao().all().single()
        db.transactionDao().put(t.copy(syncStatus="SYNCED"))
        repo.compact(t.deleteAfter!!-1)
        assertEquals(1,db.transactionDao().all().size)
        repo.compact(t.deleteAfter)
        assertTrue(db.transactionDao().all().isEmpty())
        assertEquals(1,db.deletionDao().all().size)
        assertEquals(12345L,balances(repo.current()).getValue("BANK"))
    }
    @Test fun queuedDependenciesKeepStrictOrder()=runBlocking {
        repo.initialize()
        repo.queue("TRANSACTION","income","INSERT","{}")
        repo.queue("TRANSACTION","expense","INSERT","{}")
        val rows=db.syncQueueDao().all()
        assertTrue(rows.zipWithNext().all { (a,b) -> a.createdAt<b.createdAt })
        assertEquals("income",rows[rows.size-2].entityId)
        assertEquals("expense",rows.last().entityId)
    }
    @Test fun transfersCompactAndExpireWithoutChangingEitherAccountOrExpenses()=runBlocking {
        repo.initialize()
        db.transactionDao().put(oldRow().copy(type="TRANSFER",destination="CASH",categoryId=null))
        val before=balances(repo.current())
        repo.compact(1791500000000)
        assertEquals(before,balances(repo.current()))
        assertEquals(0L,repo.current().summaries.sumOf { it.expenseMinor })
        assertEquals(2,repo.current().summaries.size)
        val row=db.transactionDao().all().single()
        assertEquals("TRASHED",row.summaryStatus)
        repo.compact(1791500000000)
        assertEquals(before,balances(repo.current()))
        db.transactionDao().put(row.copy(syncStatus="SYNCED"))
        repo.compact(row.deleteAfter!!)
        assertTrue(db.transactionDao().all().isEmpty())
        assertEquals(before,balances(repo.current()))
    }
    @Test fun pendingLocalMonthSurvivesRemoteSnapshot()=runBlocking {
        repo.initialize(); val t=oldRow(); db.transactionDao().put(t)
        repo.queue("TRANSACTION",t.id,"INSERT","{}")
        repo.compact()
        repo.merge(LedgerSnapshot())
        assertEquals(12345L,balances(repo.current()).getValue("BANK"))
        assertEquals(1,db.monthlySummaryDao().all().single().transactionCount)
    }
    @Test fun serverTombstoneRemovesLegacyBackupAndDoesNotResurrect()=runBlocking {
        repo.initialize(); val t=oldRow();db.transactionDao().put(t)
        repo.queue("TRANSACTION",t.id,"INSERT","private detail")
        repo.merge(LedgerSnapshot(deletions=listOf(DeletionEntity(t.id,owner,1791500000000))))
        assertTrue(db.transactionDao().all().isEmpty())
        assertFalse(db.syncQueueDao().all().any { it.entityId==t.id })
        repo.initialize()
        assertTrue(db.transactionDao().all().isEmpty())
    }
    @Test fun repeatedDecisionKeepsReceiptAndOppositeDecisionReplacesIt()=runBlocking {
        repo.queue("LOAN_EVENT","event","ACCEPT","{}")
        val original=db.syncQueueDao().all().single()
        db.syncQueueDao().put(original.copy(attempts=3,lastError="Old failure"))
        repo.queue("LOAN_EVENT","event","ACCEPT","{}")
        val repeated=db.syncQueueDao().all().single()
        assertEquals(original.id,repeated.id)
        assertEquals(0,repeated.attempts)
        assertNull(repeated.lastError)
        repo.queue("LOAN_EVENT","event","REJECT","{}")
        val replaced=db.syncQueueDao().all().single()
        assertEquals("REJECT",replaced.action)
        assertNotEquals(original.id,replaced.id)
    }
    @Test fun excessiveRepaymentCannotBeAcceptedButCanBeRejected()=runBlocking {
        val loan=LoanEntity("loan",owner,"other",1000,"BDT","","PARTIALLY_REPAID","other","CASH","CASH",900,1,1,null,null,null,"NOT_REQUIRED","SYNCED",1,null)
        db.loanDao().put(loan)
        val event=LoanEventEntity("event",loan.id,"REPAYMENT",200,"other",null,"PENDING",2,"SYNCED")
        db.loanEventDao().put(event)
        val loans=LoanRepository(repo)
        try { loans.decideEvent(event.id,true); fail("Must reject overpayment") } catch(_:IllegalArgumentException) { }
        assertTrue(db.syncQueueDao().all().isEmpty())
        loans.decideEvent(event.id,false)
        assertEquals("REJECT",db.syncQueueDao().all().single().action)
        assertEquals(900L,db.loanDao().all().single().repaidMinor)
    }
    @Test fun migration2PreservesFailedCommandsAndFinancialData()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val name="migration2-${UUID.randomUUID()}.db"
        val helper=FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(object: SupportSQLiteOpenHelper.Callback(2) {
            override fun onCreate(db:SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE movements (id TEXT NOT NULL PRIMARY KEY,kind TEXT NOT NULL,amount INTEGER NOT NULL,account TEXT NOT NULL,destination TEXT,category TEXT,person TEXT,note TEXT NOT NULL,occurredAt INTEGER NOT NULL)")
                Migration1to2.migrate(db)
                db.execSQL("INSERT INTO sync_queue VALUES ('receipt','LOAN_EVENT','event','REJECT','{}',100,3,200)")
                db.execSQL("INSERT INTO movements VALUES ('income','INCOME',100000,'CASH',NULL,NULL,NULL,'original',1600000000000)")
                db.execSQL("INSERT INTO monthly_summaries VALUES ('month','owner',2026,10,'owner:other','CASH',1000,250,3,1,1)")
            }
            override fun onUpgrade(db:SupportSQLiteDatabase,oldVersion:Int,newVersion:Int) {}
        }).build())
        helper.writableDatabase; helper.close()
        val migrated=Room.databaseBuilder(context,LedgerDatabase::class.java,name).addMigrations(Migration2to3,Migration3to4).allowMainThreadQueries().build()
        try {
            val row=migrated.syncQueueDao().all().single()
            assertEquals("receipt",row.id)
            assertEquals("REJECT",row.action)
            assertEquals(0,row.attempts)
            assertNull(row.lastError)
            assertEquals(100000L,migrated.movements().all().single().amount)
            assertTrue(migrated.recordTrashDao().all().isEmpty())
            val summary=migrated.monthlySummaryDao().all().single()
            assertEquals(1000L,summary.incomeMinor)
            assertEquals(250L,summary.expenseMinor)
            assertEquals(0L,summary.transferInMinor)
            assertEquals(0L,summary.transferOutMinor)
        } finally { migrated.close();context.deleteDatabase(name) }
    }
    @Test fun migrationPreservesAllOldRowsAndImportsOnlyOnce()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val name="migration-${UUID.randomUUID()}.db"
        val helper=FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(object: SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db:SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE movements (id TEXT NOT NULL PRIMARY KEY,kind TEXT NOT NULL,amount INTEGER NOT NULL,account TEXT NOT NULL,destination TEXT,category TEXT,person TEXT,note TEXT NOT NULL,occurredAt INTEGER NOT NULL)")
                db.execSQL("INSERT INTO movements VALUES ('income','INCOME',100000,'CASH',NULL,NULL,NULL,'original',1600000000000)")
                db.execSQL("INSERT INTO movements VALUES ('loan','LEND',20000,'CASH',NULL,NULL,'Rahim','private',1600000000001)")
            }
            override fun onUpgrade(db:SupportSQLiteDatabase,oldVersion:Int,newVersion:Int) {}
        }).build())
        helper.writableDatabase; helper.close()
        val migrated=Room.databaseBuilder(context,LedgerDatabase::class.java,name).addMigrations(Migration1to2, Migration2to3, Migration3to4).allowMainThreadQueries().build()
        try {
            val r=TransactionRepository(migrated,owner);r.initialize();r.initialize()
            assertEquals(2,migrated.movements().all().size)
            assertEquals(1,migrated.transactionDao().all().size)
            assertEquals(1,r.legacy().size)
            assertTrue(migrated.loanDao().all().isEmpty()) // No invented shared identity/approval.
            assertEquals(1,migrated.syncQueueDao().all().count { it.entityType=="LEGACY_IMPORT" })
            assertEquals(80000L,balances(r.current(),r.legacy(),owner).getValue("CASH"))
        } finally { migrated.close();context.deleteDatabase(name) }
    }

    @Test fun restoreQueueSurvivesDeletionMarkersAndRestoredSnapshotsClearThem()=runBlocking {
        repo.initialize()
        val row=oldRow().copy(occurredAt=System.currentTimeMillis())
        val trash=RecordTrashEntity(owner,"TRANSACTION",row.id,LedgerJson.encodeToString(row),System.currentTimeMillis(),System.currentTimeMillis()+TRASH_RETENTION_MS)
        val deleted=DeletionEntity(row.id,owner,System.currentTimeMillis())
        repo.merge(LedgerSnapshot(deletions=listOf(deleted),trash=listOf(trash),recoverySupported=true))
        repo.restore("TRANSACTION",row.id);repo.restore("TRANSACTION",row.id)
        repo.compact()
        assertEquals(1,db.syncQueueDao().all().count { it.action=="RESTORE" && it.entityId==row.id })
        assertTrue(db.transactionDao().all().isEmpty())
        assertEquals(1,db.recordTrashDao().all().size)
        repo.merge(LedgerSnapshot(transactions=listOf(row.copy(syncStatus="SYNCED")),recoverySupported=true))
        assertEquals(row.id,db.transactionDao().all().single().id)
        assertTrue(db.deletionDao().all().isEmpty())
        assertTrue(db.recordTrashDao().all().isEmpty())
    }

    @Test fun recoveryTrashRejectsOtherOwnersAndExpiresWithoutAffectingMonthlyHistory()=runBlocking {
        repo.initialize()
        val summary=MonthlySummaryEntity("summary",owner,2020,9,categoryKey(owner,"other"),"CASH",10000,1250,4,0,1)
        val now=System.currentTimeMillis()
        val trash=RecordTrashEntity(owner,"TRANSACTION","removed","{}",now-TRASH_RETENTION_MS,now)
        db.monthlySummaryDao().put(summary)
        db.recordTrashDao().put(listOf(trash))
        repo.compact(now)
        assertTrue(db.recordTrashDao().all().isEmpty())
        assertEquals(summary,db.monthlySummaryDao().all().single())
        try { repo.merge(LedgerSnapshot(trash=listOf(trash.copy(userId="another-owner")),recoverySupported=true)); fail("Cross-owner Trash must fail") }
        catch (_:IllegalArgumentException) { }
        assertEquals(summary,db.monthlySummaryDao().all().single())
    }
}
