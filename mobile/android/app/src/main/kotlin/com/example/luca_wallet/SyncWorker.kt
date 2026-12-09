package com.example.luca_wallet

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Aggiornamento in background: riscarica il DB da OneDrive se è cambiato ([DbOneDrive]),
 * allinea la coda ([CodaOneDrive]) e ridisegna il widget. Periodico se attivato in
 * Impostazioni, e una tantum dal pulsante di aggiornamento del widget.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        if (!DbOneDrive.configurato(ctx)) return@withContext Result.success()
        try {
            val esito = DbOneDrive.aggiorna(ctx)
            // Anche la coda, nello stesso giro: con DB e coda aggiornati insieme il saldo del
            // widget resta giusto senza aprire l'app. Best-effort: il DB è già a posto.
            try { CodaOneDrive.sincronizza(ctx) } catch (_: Exception) {}
            if (esito == DbOneDrive.Esito.AGGIORNATO) NotifHelper.notifyDbUpdated(ctx)
            Result.success()
        } catch (_: OneDriveAuth.LoginRichiesto) {
            // Ritentare non serve: lo dirà l'app alla prossima apertura, col pulsante per ricollegarsi.
            Result.success()
        } catch (_: DbOneDrive.NonTrovato) {
            Result.success()   // idem: va riscelto il DB, e lo dice l'app
        } catch (e: Graph.Errore) {
            if (e.codice == 408 || e.codice == 429 || e.codice >= 500) Result.retry() else Result.success()
        } catch (_: Exception) {
            Result.retry()     // rete caduta a metà, timeout: si riprova più tardi
        } finally {
            AccountsWidget.updateAll(ctx)
        }
    }

    companion object {

        private const val WORK_NAME = "db_sync"
        private const val WORK_ORA = "db_sync_ora"

        fun schedule(context: Context, intervalHours: Int) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                intervalHours.toLong(), TimeUnit.HOURS
            ).setConstraints(conRete()).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        /**
         * Un giro adesso (pulsante del widget). In un worker e non nel ricevitore del widget:
         * scaricare il DB può durare più dei pochi secondi concessi a un broadcast.
         */
        fun oraUnaVolta(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(conRete()).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_ORA, ExistingWorkPolicy.KEEP, request)
        }

        private fun conRete() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        /** Chiamato all'avvio dell'app per ripristinare il job se era abilitato. */
        fun ensureScheduled(context: Context) {
            val prefs = context.getSharedPreferences("luca_wallet", Context.MODE_PRIVATE)
            if (prefs.getBoolean("sync_enabled", false)) {
                schedule(context, prefs.getInt("sync_interval_hours", 6))
            }
        }
    }
}
