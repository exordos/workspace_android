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

import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.MessageUIO
import kotlinx.serialization.Serializable

/** Kept in encrypted preferences, never in the server history or WorkManager data. */
@Serializable
internal data class QueuedText(
    val serverUrl: String,
    val project: String,
    val author: String,
    val stream: String,
    val topic: String,
    val id: String,
    val timestamp: String,
    val content: String,
    val failed: Boolean = false,
    val draftUuid: String? = null,
    val draftRevision: Int? = null,
    val delivered: Boolean = false,
) {
    fun asMessage(): MessageUIO = MessageUIO(
        id, timestamp, timestamp, stream, topic, author, author,
        MessagePayloadUIO("markdown", content), true, emptyMap(), false, project,
    )

    override fun toString() = "QueuedText([redacted])"
}
