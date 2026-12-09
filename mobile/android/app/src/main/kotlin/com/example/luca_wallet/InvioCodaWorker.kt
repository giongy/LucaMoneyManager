package com.example.luca_wallet

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Invia a OneDrive ciò che aspetta nell'outbox e aggiorna la copia locale della coda: un giro di
 * [CodaOneDrive.sincronizza]. WorkManager lo esegue anche ad app chiusa, quando c'è rete.
 *
 * Esiti:
 *  - rete assente, timeout, errori 5xx/429 di Graph → si riprova più tardi (backoff);
 *  - login da rifare → notifica e stop: ritentare non servirebbe, e l'outbox resta com'è;
 *  - altri errori di Graph (4xx) → stop; il prossimo salvataggio o la prossima apertura
 *    dell'app lo rimettono in coda.
 */
class InvioCodaWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        if (!PendingQueue.isAvailable(ctx)) return@withContext Result.success()
        try {
            CodaOneDrive.sincronizza(ctx)
            AccountsWidget.updateAll(ctx)
            Result.success()
        } catch (e: OneDriveAuth.LoginRichiesto) {
            NotifHelper.notifyOneDrive(ctx, e.message ?: "Serve accedere di nuovo a OneDrive")
            Result.failure()
        } catch (e: Graph.Errore) {
            if (e.codice == 408 || e.codice == 429 || e.codice >= 500) Result.retry() else Result.failure()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "invio_coda"

        /**
         * Accoda un giro. APPEND_OR_REPLACE: se un giro sta già girando, il nuovo parte dopo
         * (così un movimento salvato a metà giro non aspetta il prossimo evento); se il giro
         * precedente era fallito, la catena riparte da questo.
         */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<InvioCodaWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}
