# v1 implementation and deployment

Implemented in the Android development build on 10 October 2026. This is source/build validation, not a production deployment or a phone acceptance test.

## 27 November update: compact history and recoverable Undo

Android **0.3.2** uses Room version **4**. Its 3→4 migration preserves existing records, queues and monthly totals, adds transfer totals, and caches recovery Trash. The hosted recovery migration was applied on **27 November 2026** to `qjoenlyqeifxptyccqdd`; update every client to 0.3.2 before using compacted transfers and recovery.

- Monthly cleanup consolidates closed-month income, expenses and transfers by **month, category and account**. All amounts are summed; it does not keep one arbitrary sample transaction. Expense/category history and each account's balance survive deletion of individual details. Transfers have separate incoming/outgoing totals and never inflate expense reports. Outstanding/private/shared loan histories remain separate so debt and participant approvals are preserved.
- Original closed-month details remain in **History → Trash → Monthly archive** for 30 days. These originals are already included in monthly totals. After expiry, acknowledged originals and their legacy backup are deleted; the totals remain. Small deletion markers and command receipts remain to stop old devices from uploading deleted originals again. This reduces live row payload and future storage growth; allocated PostgreSQL files do not necessarily shrink immediately after DELETE.
- **Reverse & move to Trash** is inside the affected record's card. Its confirmation identifies the amount, account and date and explains that this is a financial reversal, not monthly storage cleanup. Reversed income, expenses, transfers, private loan records, shared loans and shared repayments have a separate 30-day recovery copy under **Removed records · recoverable**. **Restore record** reapplies the original exactly once if current funds and repayment rules allow it. Failed restores keep the recovery copy. Old restored transactions contribute to their original month's totals.
- The client checks the server's recovery capability before sending Undo or Restore. Until the hosted migration is applied and a sync succeeds, it cannot send those commands to the old permanently deleting API. Offline commands use the saved capability; every upload checks the current server again.
- Monthly totals preserve amounts and categories, not every original note or timestamp. Details already purged before this update cannot be reconstructed from totals. Undo performed before the recovery migration has no guaranteed recovery copy.

## 24 October update: private loans, lender receipts and undo

- **Add record → Give loan / Borrow → Name only · no app account** creates a private loan using the person's name. Names are trimmed, repeated spaces collapsed, and existing spelling reused without case sensitivity. No friendship or counterparty account is created. **Loan repayment → Name only** records repayment received or paid against that person's net outstanding balance, using the selected account.
- Lenders can select **Record repayment received** on a shared loan. The server confirms this receipt directly, checks borrower funds and outstanding debt, and updates both balances. Borrower-initiated repayment proposals and principal corrections still require counterparty approval. Shared receipts remain queued while offline and affect balances after sync.
- The original **History → Undo transaction** command reverses income, expenses, transfers and private loan records. The November update adds recovery and labels it **Reverse & move to Trash**. Original records still retained in monthly Trash can be reversed with their monthly summaries adjusted. Shared loan details let the lender reverse a confirmed repayment or an active loan with no repayments. Cancelled loans and undone shared repayments remain visible as activity.
- Undo queues on the device and takes effect after server validation. It cannot leave accounts negative or invalidate subsequent private repayments. Undo dependent records first, then use **Cloud sync → Retry sync** if the original undo was rejected. Deletion markers prevent an old device or offline import from restoring an undone private record.
- That build used Room version 3; the current build upgrades it to version 4 without deleting existing data. No hosted deployment is performed by these source changes.

## Implemented behavior

- Room schema version 2 adds transactions, monthly summaries, shared loans, loan events, categories, friendships, profile cache, a persistent command queue, and deletion markers. The 1→2 migration preserves the original movements table. Repository initialization imports original personal records and queues a single atomic migration of the old history.
- Home, Ledger, Add, Loans and Profile navigation includes income, expenses, transfers, loan proposals, repayments, custom categories, username discovery, friend requests, shared decisions, correction proposals, and sync status.
- Writes go to Room first. WorkManager retries queued commands with exponential backoff, up to three attempts per entry; Profile offers an explicit retry. Connectivity changes enqueue a sync; periodic polling covers missed Realtime notifications. Background tasks are scoped to the signed-in owner and cancelled on sign-out.
- Closed-month income, expenses and transfers are summarized by month, category **and account**. Summarizing both sides of transfers preserves account balances after detail deletion. Loan records remain individual. Month boundaries use Asia/Dhaka consistently on Android and PostgreSQL.
- Originals enter Trash for 30 days. Summaries retain their totals permanently. Unsynchronized originals are retained until the server acknowledges their summaries. Synced originals are purged locally on the next cleanup run after expiration; the server sweep runs hourly when Cron is enabled. Android background scheduling is approximate, particularly when the device is powered off.
- Deletion markers prevent stale devices from restoring expired originals. Cleanup removes the original Room/server movement backup and queued transaction payloads as well as the current transaction row. Command receipts contain no transaction details.
- Shared loan proposals require an accepted friendship and the other participant's approval. Proposals do not change balances. Lenders can directly record repayment receipts; borrower proposals require approval. Confirmed repayments check the outstanding amount and borrower funds. Corrections create a replacement loan with the prior repayments carried forward, preserve the superseded original, and reject other pending events against it.

## Existing private loans

Old records have names, not verified account IDs or mutual approvals. They remain private legacy records and retain their original account/debt effects. They are never automatically converted into confirmed shared agreements. Server `legacy_movements` and the local original movements table preserve this history; the Loans screen shows its private balances. Cloud-only legacy history is downloaded in the owner-scoped snapshot.

The Profile action **Import original offline ledger into this account** explicitly copies the original unsigned ledger into the selected account. Its history is imported in chronological order, with idempotent IDs. It does not silently attach the device's private history to every account. Existing private loans support the same name-only repayment and undo controls as newly entered private loans.

## Hosted database setup

Apply these files, in order, using an administrator connection or the Supabase SQL editor:

1. `supabase/migrations/001_private_ledger.sql` — only if the original schema is not already installed.
2. `supabase/migrations/002_v1_schema.sql`.
3. `supabase/migrations/003_shared_loans.sql`.
4. `supabase/migrations/20261024145351_undo_private_loans.sql`.
5. [`20261127015235_recoverable_trash_and_transfer_summaries.sql`](../supabase/migrations/20261127015235_recoverable_trash_and_transfer_summaries.sql).

The recovery migration was applied to the hosted project on **27 November 2026**, after local PostgreSQL 15 validation. Deployment used one guarded transaction and checked every existing ledger owner's account balances before and after; all balances were unchanged. The project had no CLI migration-history table, so only the prepared recovery SQL file was executed; earlier schema scripts were not replayed. The hosted [read-only permissions audit](../supabase/checks/data_api_access.sql) passed all **21** checks. Apply only outstanding migrations to other projects; do not rerun existing table creation or reset the project. Update **every device to Android 0.3.2** and sync; older clients cannot account for compacted transfer totals. Recovery controls become available when the server advertises support.

Hosted verification confirmed both transfer summary columns, the recovery table/function contract, schema-cache refresh, and anonymous access rejection for `record_trash`. The existing `ledger-trash-cleanup` job is active at `17 * * * *`, calling `private.ledger_sweep()`. A completed run of the updated cleanup job and the new recovery flow on a phone have not yet been verified.

Hosted security advisors returned three pre-existing warnings: anonymous and authenticated execution permissions on the unrelated `public.rls_auto_enable()` security-definer helper, and disabled Auth leaked-password protection. These were not changed by the recovery deployment; no migration-object permissions failed the audit.

Enable Supabase Cron before applying 003 or the new recovery migration to register the hourly `ledger-trash-cleanup` job automatically. If Cron is enabled afterward, register it as an administrator:

```sql
select cron.schedule('ledger-trash-cleanup', '17 * * * *', 'select private.ledger_sweep()');
```

Verify the job exists and succeeds in the Cron dashboard. Without Cron, cleanup still happens during authenticated snapshot pulls, but there is no server background deletion while every device is offline. Migration 003 adds the shared tables to `supabase_realtime` when that publication exists. Verify Realtime replication in the dashboard and test with two accounts.

Clients have SELECT-only access to new financial tables. Explicitly authorized command functions in the private schema validate ownership, participant roles, amount bounds and state transitions. Public wrappers are security invoker. The private functions that need cross-party writes use a fixed empty search path and explicit `auth.uid()` checks. One transaction advisory lock serializes financial mutations and sweeps; this favors correctness for the initial app over high write throughput.

## Optional blockchain

No registry deployment or wallet is configured. Ordinary ledger use does not require either.

The build includes deterministic UTF-8 payloads, Keccak-256, cryptographically random salts stored with Android Keystore-backed encryption, chain/contract domain separation, Amoy EIP-681 wallet requests, and confirmation receipt verification. Hashes are prepared only after mutual loan approval. Submission does not count as confirmation: verification checks chain ID 80002, successful receipt, configured registry address, the `Confirmed` event and payload hash, and at least 12 subsequent blocks. Failed/submitted checks retry during later sync runs.

To enable the proof controls, deploy `SharedAgreementRegistry.sol` on Amoy, arrange compatible external wallets for both parties, and set public `AMOY_REGISTRY` and HTTPS `AMOY_RPC_URL` values in `android/local.properties`, then rebuild. Never put wallet private keys in the app. The proposer opens a hash proposal in their wallet; the other wallet must approve that agreement on the registry before its confirmation transaction is supplied to the app.

Proof state is currently stored on the device and bound to the immutable accepted agreement (repayments do not invalidate it). It is not synchronized as an authoritative server proof. Wallet-to-user identity binding, cross-device salt exchange, hosted proof verification, and live wallet/Amoy acceptance tests remain necessary before offering blockchain proofs as a shared production feature. Contract wallet approvals alone do not establish the wallets' connection to the app's user IDs.

## Verification

27 November recovery validation: **49 Android tests passed**, the **0.3.2 debug APK built**, and **lint passed with 0 errors / 14 advisory warnings** about dependency/SDK freshness, backup compatibility and KAPT; **105 local PostgreSQL checks passed**, including monthly transfer preservation, restore authorization, idempotency, expiry and the storage sample. Tests use a standalone disposable PostgreSQL 15 server. Hosted deployment on PostgreSQL 17.11 passed the balance-preservation guard and all 21 permission checks; the recovery schema and active Cron schedule were verified. Hosted security-advisor warnings are recorded above. Phone recovery testing and a completed updated Cron run remain pending.

24 October validation: **36 Android tests passed** (0 failures/errors/skips), **debug APK built**, **lint: 0 errors / 5 warnings**, and **69 PostgreSQL regression checks passed**, including the follow-up audit with automatic Data API grants disabled. Android validation used Gradle's offline mode. Lint warnings concern SDK/backup configuration and KAPT usage.

From `android/`:

```bash
./gradlew testDebugUnitTest assembleDebug lintDebug
```

The Room tests exercise actual SQLite migrations, preservation of old loans, compaction idempotency, both sides of compacted transfers, pending offline summary merging, recovery queues, Trash deadlines, balance preservation and deletion markers. Hash tests verify the Ethereum Keccak vector, domain separation, approval gating and Amoy request format. Existing accounting and Supabase transport tests remain included.

Against a disposable local PostgreSQL instance:

```bash
PGHOST=/path/to/local/socket PGPORT=55441 python3 supabase/tests/test_v1.py
```

The database suite covers both participants and outsiders, self-approval rejection, idempotent retries, lender receipts, repayments, corrections, private names, legacy imports, Trash expiry, undo and restore of transactions and shared loans, concurrent restores, current-funds checks, summary preservation and stale-client resurrection prevention. A storage check consolidates 100 old expenses into one category/account summary, purges the details and compares the retained summary/marker row payload with the originals. It creates and removes its own test database.

Before release, verify two real accounts on devices: offline save/reconnect, process death, sign-out/account switching, Realtime approvals, duplicate retries, and the deployed Cron job. No hosted, emulator/phone, or live Amoy run was performed in this implementation session.

References checked for the integration: [Supabase changelog](https://supabase.com/changelog), [Kotlin Realtime](https://supabase.com/docs/reference/kotlin/subscribe), [Kotlin RPC](https://supabase.com/docs/reference/kotlin/rpc), [RLS](https://supabase.com/docs/guides/database/postgres/row-level-security), and [WorkManager](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started). The project retains Supabase Kotlin 2.6.1; compilation validates the pinned API usage.
