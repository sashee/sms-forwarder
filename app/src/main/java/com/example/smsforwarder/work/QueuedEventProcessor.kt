package com.example.smsforwarder.work

import com.example.smsforwarder.AppContainer
import com.example.smsforwarder.data.QueuedEventEntity
import com.example.smsforwarder.heartbeat.HeartbeatRunner
import com.example.smsforwarder.net.HttpRequest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object QueuedEventProcessor {
    suspend fun deliverNow(appContainer: AppContainer, eventId: Long, now: Long = System.currentTimeMillis()): Boolean {
        val event = appContainer.eventRepository.getQueuedEvent(eventId) ?: return true
        return deliverNow(appContainer, event, now)
    }

    /**
     * Attempts delivery once, then retries a failed event in the background so the calling broadcast
     * receiver can finish within Android's time limit. Returns the retry job, or null if none was needed.
     * Events that are still undelivered afterwards stay queued for the heartbeat to recover.
     */
    suspend fun deliverWithFastRetries(
        appContainer: AppContainer,
        eventId: Long,
        maxRetries: Int = HeartbeatRunner.maxFastRetries,
        retryDelayMillis: Long = HeartbeatRunner.fastRetryDelayMillis,
    ): Job? {
        if (deliverNow(appContainer, eventId)) {
            return null
        }
        // UNDISPATCHED: the wakelock is already held when this returns, so the device cannot fall asleep
        // between the receiver finishing and the retries starting.
        return appContainer.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            appContainer.wakeGuard.withWakeLock("event-retry", HeartbeatRunner.RETRY_WAKELOCK_TIMEOUT_MILLIS) {
                retryDelivery(appContainer, eventId, maxRetries, retryDelayMillis)
            }
        }
    }

    private suspend fun retryDelivery(appContainer: AppContainer, eventId: Long, maxRetries: Int, retryDelayMillis: Long) {
        val delivered = (1..maxRetries).any { attempt ->
            appContainer.eventRepository.addLog(
                "Queued event $eventId will fast-retry in ${retryDelayMillis / 1000L}s (attempt $attempt/$maxRetries)",
            )
            delay(retryDelayMillis)
            // Re-reads the queue, so an event delivered by another path in the meantime is not sent again.
            deliverNow(appContainer, eventId)
        }
        if (!delivered) {
            appContainer.eventRepository.addLog(
                "Queued event $eventId exhausted $maxRetries fast retries; waiting for heartbeat retry",
            )
        }
    }

    suspend fun drainAll(appContainer: AppContainer, now: Long = System.currentTimeMillis()): Int {
        return appContainer.eventRepository.allQueuedEvents()
            .fold(0) { deliveredCount, event ->
                deliveredCount + if (deliverNow(appContainer, event, now)) 1 else 0
            }
    }

    suspend fun drainOlderThan(appContainer: AppContainer, minimumAgeMillis: Long, now: Long = System.currentTimeMillis()): Int {
        return appContainer.eventRepository.allQueuedEvents()
            .filter { now - it.eventTimestamp >= minimumAgeMillis }
            .fold(0) { deliveredCount, event ->
                deliveredCount + if (deliverNow(appContainer, event, now)) 1 else 0
            }
    }

    private suspend fun deliverNow(appContainer: AppContainer, event: QueuedEventEntity, now: Long): Boolean {
        return try {
            val responseCode = appContainer.httpClient.send(
                HttpRequest(
                    url = event.url,
                    method = event.method,
                    contentType = event.contentType,
                    body = event.body,
                ),
            )
            if (responseCode in 200..299) {
                appContainer.eventRepository.markDelivered(event.id)
                appContainer.eventRepository.addLog("Delivered ${event.type} event ${event.eventId} with $responseCode")
                true
            } else {
                recordFailure(appContainer, event, now, "HTTP $responseCode")
                false
            }
        } catch (error: Exception) {
            recordFailure(appContainer, event, now, error.message ?: error::class.java.simpleName)
            false
        }
    }

    private suspend fun recordFailure(appContainer: AppContainer, event: QueuedEventEntity, now: Long, reason: String) {
        val nextAttemptAt = now + HeartbeatRunner.INTERVAL_MILLIS
        appContainer.eventRepository.scheduleRetry(event.id, event.attemptCount + 1, nextAttemptAt)
        appContainer.eventRepository.addLog(
            "Queued ${event.type} event ${event.eventId} remains pending until heartbeat retry: $reason",
        )
    }
}
