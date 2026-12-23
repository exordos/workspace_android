/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.exordos.workspace.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.exordos.workspace.WorkspaceApplication
import com.exordos.workspace.data.push.PushKeyStore
import com.exordos.workspace.data.push.PushRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** One durable refresh per conversation. WorkManager receives only route identifiers. */
class ConversationSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as WorkspaceApplication
        val outbox = inputData.getString(OUTBOX)
        if (outbox != null) {
            val server = app.serverRepository.getServer(outbox) ?: return@withContext Result.success()
            val exhausted = runAttemptCount >= 6
            val done = app.eventsRepositoryStore.getOrCreate(server).flushOutbox(finalAttempt = exhausted)
            return@withContext if (done) Result.success() else if (exhausted) Result.failure() else Result.retry()
        }
        val route = inputData.getString(ROUTE)?.let { Json.decodeFromString<PushRoute>(it) }
            ?: return@withContext Result.failure()
        val registration = PushKeyStore(app).get(route.serverId)
        if (registration == null || registration.disabled || registration.organizationUuid != route.organizationUuid ||
            registration.userUuid != route.userUuid || registration.projectUuid != route.projectUuid) {
            return@withContext Result.success()
        }
        val server = app.serverRepository.getServer(route.serverId) ?: return@withContext Result.success()
        val done = try {
            app.eventsRepositoryStore.getOrCreate(server).refreshFromPush(route)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (done) Result.success() else if (runAttemptCount < 4) Result.retry() else Result.failure()
    }

    internal companion object {
        private const val ROUTE = "route"
        private const val OUTBOX = "outbox"

        fun enqueueOutbox(context: Context, serverId: String) {
            val work = OneTimeWorkRequestBuilder<ConversationSyncWorker>()
                .setInputData(workDataOf(OUTBOX to serverId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "outbox-$serverId", ExistingWorkPolicy.APPEND_OR_REPLACE, work,
            )
        }

        fun enqueue(context: Context, route: PushRoute) {
            val work = OneTimeWorkRequestBuilder<ConversationSyncWorker>()
                .setInputData(workDataOf(ROUTE to Json.encodeToString(route)))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "conversation-${route.conversationIdentity}", ExistingWorkPolicy.REPLACE, work,
            )
        }
    }
}
