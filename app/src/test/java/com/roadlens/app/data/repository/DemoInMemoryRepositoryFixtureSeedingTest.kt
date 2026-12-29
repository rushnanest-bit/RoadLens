package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.ReportGeoJsonExporter
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DemoInMemoryRepositoryFixtureSeedingTest {

    private fun sessionSpec(
        id: String,
        startedAt: Long = 10_000L,
        endedAt: Long? = 20_000L,
        status: String = "COMPLETED",
        vehicle: String = "KA-01-F1",
        route: String = "Corridor-1",
        sourceMode: String = "VIDEO",
        distanceM: Float = 1_250f,
        gpsFixes: Int = 40,
        frames: Int = 120
    ) = DemoFixtureSessionSpec(
        sessionId = id, vehicleLabel = vehicle, routeLabel = route,
        startedAt = startedAt, endedAt = endedAt, status = status,
        distanceM = distanceM, validGpsFixCount = gpsFixes, totalAnalyzedFrames = frames,
        sourceMode = sourceMode, startLocation = "Start Gate",
        stopLocation = if (status == "COMPLETED") "End Gate" else null,
        operatorLabel = "Fleet Ops"
    )

    private fun detectionSpec(
        eventId: Long? = null,
        sessionId: String,
        capturedAt: Long = 12_000L,
        classId: Int = 3,
        className: String? = null,
        confidence: Float = 0.89f,
        lat: Double? = 12.9716,
        lon: Double? = 77.5946,
        locationSource: String = DemoInMemoryRepository.DEMO_FIXTURE_SOURCE,
        reviewStatus: String = "PENDING",
        finalClassId: Int? = null,
        reviewerClass: String? = null,
        severity: String? = null,
        notes: String? = null,
        reviewerLabel: String? = null,
        reviewedAt: Long? = null
    ) = DemoFixtureDetectionSpec(
        eventId = eventId, sessionId = sessionId, capturedAt = capturedAt,
        classId = classId, className = className, confidence = confidence,
        left = 10f, top = 20f, right = 110f, bottom = 120f,
        imageWidth = 640, imageHeight = 480,
        latitude = lat, longitude = lon,
        gpsAccuracyM = if (locationSource == "GPS") 6.5f else null,
        locationSource = locationSource,
        evidencePath = "demo/ev_$capturedAt.jpg",
        originalEvidencePath = "demo/orig_$capturedAt.jpg",
        reviewStatus = reviewStatus, finalClassId = finalClassId, reviewerClass = reviewerClass,
        severity = severity, notes = notes, reviewerLabel = reviewerLabel, reviewedAt = reviewedAt
    )

    @Test
    fun batchSeeding_preservesExactTimestampsProvenanceAndMultiSessionOrdering() = runBlocking {
        val repo = DemoInMemoryRepository()
        val result = repo.seedFixtures(
            sessions = listOf(
                sessionSpec("s-past", startedAt = 1_000_000L, endedAt = 1_060_000L, status = "COMPLETED"),
                sessionSpec("s-active", startedAt = 2_000_000L, endedAt = null, status = "ACTIVE", sourceMode = "CAMERA")
            ),
            detections = listOf(
                detectionSpec(sessionId = "s-past", capturedAt = 1_010_000L, classId = 3, lat = 12.9716, lon = 77.5946, locationSource = " DEMO_FIXTURE "),
                detectionSpec(sessionId = "s-past", capturedAt = 1_010_000L, classId = 3, lat = 12.9717, lon = 77.5946, locationSource = "GPS"),
                detectionSpec(sessionId = "s-active", capturedAt = 2_010_000L, classId = 0, lat = null, lon = null, locationSource = "UNLOCATED")
            )
        )

        assertEquals(listOf("s-past", "s-active"), result.sessionIds)
        assertEquals(listOf(1L, 2L, 3L), result.eventIds)
        assertEquals(1, result.clusterCount)

        val sPast = repo.getSessionById("s-past")!!
        assertEquals(1_000_000L, sPast.startedAt)
        assertEquals(1_060_000L, sPast.endedAt)
        assertEquals("COMPLETED", sPast.status)

        val sActive = repo.getSessionById("s-active")!!
        assertEquals(2_000_000L, sActive.startedAt)
        assertNull(sActive.endedAt)
        assertEquals("ACTIVE", sActive.status)

        val eventsDesc = repo.getAllEvents().first()
        assertEquals(listOf(3L, 2L, 1L), eventsDesc.map { it.eventId })
        val byId = eventsDesc.associateBy { it.eventId }
        assertEquals(1_010_000L, byId.getValue(1L).capturedAt)
        assertEquals("DEMO_FIXTURE", byId.getValue(1L).locationSource)
        assertEquals("GPS", byId.getValue(2L).locationSource)
        assertEquals("UNLOCATED", byId.getValue(3L).locationSource)
        assertNull(byId.getValue(3L).clusterId)

        // Equal-timestamp export ordering is deterministic ascending (eventId 1 then 2)
        val snap = repo.getSessionExportSnapshot("s-past")!!
        assertEquals(listOf(1L, 2L), snap.events.map { it.eventId })
        assertEquals(1, repo.getAllClusters().first().size)
        assertEquals(2, repo.getAllClusters().first().single().eventCount)
    }

    @Test
    fun explicitAndAutoEventIds_avoidCollisionsAndAllowLaterInsertions() = runBlocking {
        val repo = DemoInMemoryRepository()
        val first = repo.seedFixtures(
            sessions = listOf(sessionSpec("s1", startedAt = 5_000L, endedAt = 9_000L)),
            detections = listOf(
                detectionSpec(eventId = 10L, sessionId = "s1", capturedAt = 5_100L),
                detectionSpec(eventId = null, sessionId = "s1", capturedAt = 5_200L),
                detectionSpec(eventId = 2L, sessionId = "s1", capturedAt = 5_300L),
                detectionSpec(eventId = null, sessionId = "s1", capturedAt = 5_400L)
            )
        )
        assertEquals(listOf(10L, 1L, 2L, 3L), first.eventIds)

        // Later insertion into existing session with gap ID (7L) preserves nextEventId >= 11L
        val second = repo.seedFixtures(
            detections = listOf(
                detectionSpec(eventId = 7L, sessionId = "s1", capturedAt = 5_500L),
                detectionSpec(eventId = null, sessionId = "s1", capturedAt = 5_600L)
            )
        )
        assertEquals(listOf(7L, 11L), second.eventIds)

        // Live-style recordDetections allocates 12L without collision
        val liveSid = repo.startSession("V-LIVE", "R-LIVE", "CAMERA")
        repo.recordDetections(liveSid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 6_000L)
        assertEquals(12L, repo.getAllEvents().first().maxOf { it.eventId })

        // Seeding into a startSession-created session also works
        val third = repo.seedFixtures(detections = listOf(detectionSpec(sessionId = liveSid, capturedAt = 6_100L)))
        assertEquals(listOf(13L), third.eventIds)
    }

    @Test
    fun preReviewedAndRelabelledFixtures_createAuditHistoryKeepAiFieldsImmutableAndClusterCorrectly() = runBlocking {
        val repo = DemoInMemoryRepository()
        repo.seedFixtures(
            sessions = listOf(
                sessionSpec("s1", startedAt = 1_000L, endedAt = 10_000L),
                sessionSpec("s2", startedAt = 2_000L, endedAt = 10_000L)
            ),
            detections = listOf(
                // Relabelled from Longitudinal Crack (0) to Pothole (3) + CONFIRMED + CRITICAL + note
                detectionSpec(
                    eventId = 101L, sessionId = "s1", capturedAt = 3_000L,
                    classId = 0, confidence = 0.74f, lat = 12.9716, lon = 77.5946,
                    reviewStatus = "CONFIRMED", finalClassId = 3, reviewerClass = "Pothole (D40)",
                    severity = "CRITICAL", notes = "Verified deep pothole", reviewerLabel = "Inspector A", reviewedAt = 4_000L
                ),
                // Nearby pending pothole in s2 merges into the same Pothole cluster
                detectionSpec(
                    eventId = 102L, sessionId = "s2", capturedAt = 3_500L,
                    classId = 3, confidence = 0.88f, lat = 12.9717, lon = 77.5946
                ),
                // Dismissed detection is excluded from hazards, potholes, pending, and clusters
                detectionSpec(
                    eventId = 103L, sessionId = "s2", capturedAt = 3_600L,
                    classId = 3, confidence = 0.91f, lat = 12.97165, lon = 77.59465,
                    reviewStatus = "DISMISSED", notes = "Shadow artifact", reviewerLabel = "Inspector B", reviewedAt = 4_200L
                )
            )
        )

        assertEquals(2, repo.totalHazards.first())
        assertEquals(2, repo.totalPotholes.first())
        assertEquals(1, repo.pendingReviews.first())

        val events = repo.getAllEvents().first().associateBy { it.eventId }
        val relabelled = events.getValue(101L)
        assertEquals(0, relabelled.classId)
        assertEquals("Longitudinal Crack (D00)", relabelled.className)
        assertEquals(0.74f, relabelled.confidence, 1e-6f)
        assertEquals(3, relabelled.finalClassId)
        assertEquals("Pothole (D40)", relabelled.reviewerClass)
        assertEquals(3, relabelled.effectiveClassId)
        assertEquals("CONFIRMED", relabelled.reviewStatus)
        assertEquals("CRITICAL", relabelled.severity)
        assertEquals("Verified deep pothole", relabelled.notes)
        assertEquals(4_000L, relabelled.reviewedAt)

        val cluster = repo.getAllClusters().first().single()
        assertEquals("Pothole (D40)", cluster.damageClass)
        assertEquals(2, cluster.eventCount)
        assertEquals(2, cluster.distinctSessionCount)
        assertEquals("HIGH", cluster.triageLevel)
        assertEquals(cluster.clusterId, relabelled.clusterId)
        assertEquals(2, relabelled.observationCount)
        assertEquals(cluster.clusterId, events.getValue(102L).clusterId)
        assertNull(events.getValue(103L).clusterId)
        assertEquals(1, events.getValue(103L).observationCount)

        val relabelledActions = repo.getReviewActionsForEvent(101L).first()
        assertEquals(
            listOf("NOTE_UPDATED", "SEVERITY_UPDATED", "CONFIRMED", "RELABELLED"),
            relabelledActions.map { it.action }
        )
        assertTrue(relabelledActions.all { it.actionAt == 4_000L && it.reviewerLabel == "Inspector A" })

        val dismissedActions = repo.getReviewActionsForEvent(103L).first()
        assertEquals(listOf("NOTE_UPDATED", "DISMISSED"), dismissedActions.map { it.action })
        assertTrue(dismissedActions.all { it.actionAt == 4_200L && it.reviewerLabel == "Inspector B" })

        // Export snapshot + GeoJSON consistency (DEMO keeps DEMO_FIXTURE geometry, LIVE nulls it)
        val snap = repo.getFleetExportSnapshot()
        assertEquals(2, snap.sessions.size)
        assertEquals(3, snap.events.size)
        assertEquals(6, snap.reviewActions.size)
        val demoGeoJson = ReportGeoJsonExporter.generateGeoJson(snap.sessions, snap.events, snap.reviewActions, isDemo = true)
        assertTrue(demoGeoJson.contains("\"data_provenance\":\"DEMO_FIXTURE\""))
        assertTrue(demoGeoJson.contains("\"cluster_id\":${cluster.clusterId}"))
        assertTrue(demoGeoJson.contains("[77.5946,12.9716]"))
        val liveGeoJson = ReportGeoJsonExporter.generateGeoJson(snap.sessions, snap.events, snap.reviewActions, isDemo = false)
        assertFalse(liveGeoJson.contains("[77.5946,12.9716]"))
    }

    @Test
    fun invalidBatches_rejectAtomicallyWithoutPartialWritesOrCounterDrift() = runBlocking {
        val repo = DemoInMemoryRepository()
        repo.seedFixtures(
            sessions = listOf(sessionSpec("existing-s", startedAt = 5_000L, endedAt = 10_000L)),
            detections = listOf(
                detectionSpec(
                    eventId = 50L, sessionId = "existing-s", capturedAt = 6_000L,
                    reviewStatus = "CONFIRMED", reviewedAt = 7_000L
                )
            )
        )
        val sessionsBefore = repo.getAllSessions().first()
        val eventsBefore = repo.getAllEvents().first()
        val clustersBefore = repo.getAllClusters().first()
        val actionsBefore = repo.getAllReviewActions().first()

        val invalidBatches: List<Pair<String, suspend () -> Unit>> = listOf(
            "duplicate existing sessionId" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("existing-s")))
            },
            "duplicate sessionId within batch" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-dup"), sessionSpec("s-dup")))
            },
            "duplicate existing eventId" to {
                repo.seedFixtures(detections = listOf(detectionSpec(eventId = 50L, sessionId = "existing-s")))
            },
            "duplicate eventId within batch" to {
                repo.seedFixtures(
                    sessions = listOf(sessionSpec("s-new")),
                    detections = listOf(
                        detectionSpec(eventId = 51L, sessionId = "s-new"),
                        detectionSpec(eventId = 51L, sessionId = "s-new")
                    )
                )
            },
            "unknown sessionId" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "missing-s")))
            },
            "non-positive startedAt" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-bad", startedAt = 0L, endedAt = 10L)))
            },
            "completed without endedAt" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-bad", startedAt = 100L, endedAt = null, status = "COMPLETED")))
            },
            "active with endedAt" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-bad", startedAt = 100L, endedAt = 200L, status = "ACTIVE")))
            },
            "endedAt before startedAt" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-bad", startedAt = 200L, endedAt = 100L)))
            },
            "invalid session status" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-bad", status = "ARCHIVED")))
            },
            "negative distance" to {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-bad", distanceM = -1f)))
            },
            "invalid reviewStatus" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", reviewStatus = "UNKNOWN")))
            },
            "invalid severity" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", severity = "EXTREME", reviewedAt = 13_000L)))
            },
            "invalid classId" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", classId = 99)))
            },
            "mismatched className" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", classId = 3, className = "Longitudinal Crack (D00)")))
            },
            "confidence out of range" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", confidence = 1.2f)))
            },
            "invalid bbox" to {
                repo.seedFixtures(
                    detections = listOf(
                        DemoFixtureDetectionSpec(
                            sessionId = "existing-s", capturedAt = 12_000L, classId = 3, confidence = 0.8f,
                            left = 80f, top = 10f, right = 20f, bottom = 50f,
                            latitude = 12.9716, longitude = 77.5946
                        )
                    )
                )
            },
            "invalid image dimensions" to {
                repo.seedFixtures(
                    detections = listOf(
                        DemoFixtureDetectionSpec(
                            sessionId = "existing-s", capturedAt = 12_000L, classId = 3, confidence = 0.8f,
                            left = 10f, top = 10f, right = 20f, bottom = 50f,
                            imageWidth = 0, imageHeight = 480,
                            latitude = 12.9716, longitude = 77.5946
                        )
                    )
                )
            },
            "null coords for DEMO_FIXTURE" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", lat = null, lon = 77.5946)))
            },
            "NaN coords" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", lat = Double.NaN, lon = 77.5946)))
            },
            "infinite coords" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", lat = 12.9, lon = Double.POSITIVE_INFINITY)))
            },
            "out of range coords" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", lat = 91.0, lon = 77.5946)))
            },
            "UNLOCATED with coordinates" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", lat = 12.9, lon = null, locationSource = "UNLOCATED")))
            },
            "missing reviewedAt for pre-reviewed detection" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", reviewStatus = "CONFIRMED", reviewedAt = null)))
            },
            "reviewedAt before capturedAt" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", capturedAt = 12_000L, reviewStatus = "CONFIRMED", reviewedAt = 11_999L)))
            },
            "unreviewed PENDING with reviewedAt" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", reviewStatus = "PENDING", reviewedAt = 13_000L)))
            },
            "PENDING with redundant same finalClassId and reviewedAt" to {
                repo.seedFixtures(detections = listOf(detectionSpec(sessionId = "existing-s", classId = 3, finalClassId = 3, reviewStatus = "PENDING", reviewedAt = 13_000L)))
            },
            "second item fails after valid first session and detection" to {
                repo.seedFixtures(
                    sessions = listOf(sessionSpec("atomic-s")),
                    detections = listOf(
                        detectionSpec(eventId = 60L, sessionId = "atomic-s", capturedAt = 12_000L, reviewStatus = "CONFIRMED", reviewedAt = 13_000L),
                        detectionSpec(eventId = 61L, sessionId = "atomic-s", capturedAt = 12_500L, lat = 200.0, lon = 77.5)
                    )
                )
            }
        )

        for ((label, call) in invalidBatches) {
            val err = runCatching { call() }.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for [$label] but got $err", err is IllegalArgumentException)
            assertEquals("Sessions mutated after failure [$label]", sessionsBefore, repo.getAllSessions().first())
            assertEquals("Events mutated after failure [$label]", eventsBefore, repo.getAllEvents().first())
            assertEquals("Clusters mutated after failure [$label]", clustersBefore, repo.getAllClusters().first())
            assertEquals("Actions mutated after failure [$label]", actionsBefore, repo.getAllReviewActions().first())
        }

        // Verify nextEventId (51L) and nextActionId (2L) did not drift during failed batches
        val after = repo.seedFixtures(
            detections = listOf(
                detectionSpec(
                    eventId = null, sessionId = "existing-s", capturedAt = 13_000L,
                    reviewStatus = "CONFIRMED", reviewedAt = 14_000L
                )
            )
        )
        assertEquals(listOf(51L), after.eventIds)
        assertEquals(2L, repo.getReviewActionsForEvent(51L).first().single().actionId)
    }

    @Test
    fun emptyBatch_idOverflow_retirement_cancellation_andLiveIsolation() = runBlocking {
        val repo = DemoInMemoryRepository()
        val sessionEmissions = mutableListOf<List<ScanSessionEntity>>()
        val eventEmissions = mutableListOf<List<DetectionEventEntity>>()
        val clusterEmissions = mutableListOf<List<HazardClusterEntity>>()
        val sJob = launch(Dispatchers.Unconfined) { repo.getAllSessions().collect { sessionEmissions += it } }
        val eJob = launch(Dispatchers.Unconfined) { repo.getAllEvents().collect { eventEmissions += it } }
        val cJob = launch(Dispatchers.Unconfined) { repo.getAllClusters().collect { clusterEmissions += it } }

        // Empty batch is a guarded no-op with zero extra StateFlow emissions
        val emptyBefore = repo.seedFixtures()
        assertEquals(DemoFixtureSeedResult(emptyList(), emptyList(), 0), emptyBefore)
        assertEquals(1, sessionEmissions.size)
        assertEquals(1, eventEmissions.size)
        assertEquals(1, clusterEmissions.size)

        // Non-empty seed -> clusterCount == 1; subsequent empty batch returns clusterCount == 1 with no extra emission
        repo.seedFixtures(
            sessions = listOf(sessionSpec("s1", startedAt = 1_000L, endedAt = 5_000L)),
            detections = listOf(detectionSpec(sessionId = "s1", capturedAt = 2_000L))
        )
        val emptyAfter = repo.seedFixtures(emptyList(), emptyList())
        assertEquals(DemoFixtureSeedResult(emptyList(), emptyList(), 1), emptyAfter)
        assertEquals(2, sessionEmissions.size)
        assertEquals(2, eventEmissions.size)
        assertEquals(2, clusterEmissions.size)
        sJob.cancel(); eJob.cancel(); cJob.cancel()

        // ID overflow protection: Long.MAX_VALUE explicit rejected; Long.MAX_VALUE - 1L allowed, then auto allocation & recordDetections reject
        assertTrue(
            runCatching {
                repo.seedFixtures(detections = listOf(detectionSpec(eventId = Long.MAX_VALUE, sessionId = "s1", capturedAt = 3_000L)))
            }.exceptionOrNull() is IllegalArgumentException
        )
        val nearMax = repo.seedFixtures(
            detections = listOf(detectionSpec(eventId = Long.MAX_VALUE - 1L, sessionId = "s1", capturedAt = 3_000L))
        )
        assertEquals(listOf(Long.MAX_VALUE - 1L), nearMax.eventIds)
        assertTrue(
            runCatching {
                repo.seedFixtures(detections = listOf(detectionSpec(eventId = null, sessionId = "s1", capturedAt = 3_100L)))
            }.exceptionOrNull() is IllegalArgumentException
        )
        assertTrue(
            runCatching {
                repo.recordDetections("s1", listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 3_200L)
            }.exceptionOrNull() is IllegalArgumentException
        )

        // Retired repository rejects both non-empty and empty batches
        repo.markRetired()
        assertTrue(runCatching { repo.seedFixtures() }.exceptionOrNull() is DemoRepositoryRetiredException)
        assertTrue(runCatching { repo.seedFixtures(sessions = listOf(sessionSpec("s-ret"))) }.exceptionOrNull() is DemoRepositoryRetiredException)

        // Live RoadInspectionRepository remains completely isolated
        val liveEvents = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
        val liveClusters = MutableStateFlow<List<HazardClusterEntity>>(emptyList())
        val liveRepo = RoadInspectionRepository(
            injectedSessionDao = NoOpLiveSessionDao(),
            injectedEventDao = FakeLiveEventDao(liveEvents),
            injectedClusterDao = FakeLiveClusterDao(liveClusters)
        )
        assertEquals(0, liveRepo.totalSessions.first())
        assertTrue(liveRepo.getAllEvents().first().isEmpty())
    }

    @Test
    fun pendingFixturesWithReviewMetadata_requireExplicitReviewedAtAndRecordAuditActions() = runBlocking {
        val repo = DemoInMemoryRepository()
        repo.seedFixtures(
            sessions = listOf(sessionSpec("s-pend", startedAt = 10_000L, endedAt = 20_000L)),
            detections = listOf(
                detectionSpec(
                    eventId = 1L, sessionId = "s-pend", capturedAt = 11_000L,
                    reviewStatus = "PENDING", severity = "HIGH", reviewedAt = 15_000L
                ),
                detectionSpec(
                    eventId = 2L, sessionId = "s-pend", capturedAt = 12_000L,
                    reviewStatus = "PENDING", notes = "Needs reinspection", reviewedAt = 16_000L
                ),
                detectionSpec(
                    eventId = 3L, sessionId = "s-pend", capturedAt = 13_000L,
                    classId = 0, reviewStatus = "PENDING", finalClassId = 3,
                    reviewerLabel = "Lead", reviewedAt = 17_000L
                )
            )
        )

        val events = repo.getAllEvents().first().associateBy { it.eventId }
        assertEquals("PENDING", events.getValue(1L).reviewStatus)
        assertEquals("HIGH", events.getValue(1L).severity)
        assertEquals(15_000L, events.getValue(1L).reviewedAt)
        assertEquals(listOf("SEVERITY_UPDATED"), repo.getReviewActionsForEvent(1L).first().map { it.action })

        assertEquals("PENDING", events.getValue(2L).reviewStatus)
        assertEquals("Needs reinspection", events.getValue(2L).notes)
        assertEquals(16_000L, events.getValue(2L).reviewedAt)
        assertEquals(listOf("NOTE_UPDATED"), repo.getReviewActionsForEvent(2L).first().map { it.action })

        assertEquals("PENDING", events.getValue(3L).reviewStatus)
        assertEquals(0, events.getValue(3L).classId)
        assertEquals(3, events.getValue(3L).effectiveClassId)
        assertEquals(17_000L, events.getValue(3L).reviewedAt)
        val relabelAction = repo.getReviewActionsForEvent(3L).first().single()
        assertEquals("RELABELLED", relabelAction.action)
        assertEquals("Lead", relabelAction.reviewerLabel)
        assertEquals(17_000L, relabelAction.actionAt)
    }

    @Test
    fun cancelledCallerBeforeSeedFixtures_leavesNoPartialStateOrEmissions() = runBlocking {
        val repo = DemoInMemoryRepository()
        val observedSessionIds = mutableListOf<List<String>>()
        val observedEventCounts = mutableListOf<Int>()
        val collectorReady = CompletableDeferred<Unit>()
        val sCol = launch(Dispatchers.Unconfined) {
            repo.getAllSessions().collect { sessions ->
                observedSessionIds += sessions.map { it.sessionId }
                if (!collectorReady.isCompleted) collectorReady.complete(Unit)
            }
        }
        val eCol = launch(Dispatchers.Unconfined) {
            repo.getAllEvents().collect { observedEventCounts += it.size }
        }
        collectorReady.await()

        val enteredCaller = CompletableDeferred<Unit>()
        val proceedGate = CompletableDeferred<Unit>()
        val callerOutcome = CompletableDeferred<Throwable?>()
        val cancelledCaller = launch(start = CoroutineStart.UNDISPATCHED) {
            callerOutcome.complete(
                runCatching {
                    enteredCaller.complete(Unit)
                    proceedGate.await()
                    repo.seedFixtures(
                        sessions = listOf(sessionSpec("s-cancel")),
                        detections = listOf(
                            detectionSpec(
                                sessionId = "s-cancel", capturedAt = 3_300L,
                                reviewStatus = "CONFIRMED", reviewedAt = 4_000L
                            )
                        )
                    )
                }.exceptionOrNull()
            )
        }
        enteredCaller.await()
        assertFalse(callerOutcome.isCompleted)
        cancelledCaller.cancel()
        proceedGate.complete(Unit)
        cancelledCaller.join()
        sCol.cancel()
        eCol.cancel()

        assertTrue(callerOutcome.await() is CancellationException)
        assertNull(repo.getSessionById("s-cancel"))
        assertTrue(repo.getAllSessions().first().isEmpty())
        assertTrue(repo.getAllEvents().first().isEmpty())
        assertTrue(repo.getAllClusters().first().isEmpty())
        assertTrue(repo.getAllReviewActions().first().isEmpty())
        assertEquals(listOf(emptyList<String>()), observedSessionIds)
        assertEquals(listOf(0), observedEventCounts)

        // Verify nextEventId and nextActionId counters did not advance across the cancelled attempt
        val followUp = repo.seedFixtures(
            sessions = listOf(sessionSpec("s-after")),
            detections = listOf(
                detectionSpec(
                    eventId = null, sessionId = "s-after", capturedAt = 12_000L,
                    reviewStatus = "CONFIRMED", reviewedAt = 13_000L
                )
            )
        )
        assertEquals(listOf(1L), followUp.eventIds)
        assertEquals(1L, repo.getReviewActionsForEvent(1L).first().single().actionId)
    }

    @Test
    fun equalTimestampOrderingAcrossRepositories_andStateFlowSnapshotImmutability_areGuaranteed() = runBlocking {
        val sessionsBatch = listOf(
            sessionSpec("s-eq-1", startedAt = 10_000L, endedAt = 20_000L, vehicle = "V1"),
            sessionSpec("s-eq-2", startedAt = 10_000L, endedAt = 20_000L, vehicle = "V2")
        )
        val detectionsBatch = listOf(
            detectionSpec(
                sessionId = "s-eq-1", capturedAt = 15_000L, classId = 3, lat = 12.9716, lon = 77.5946,
                reviewStatus = "CONFIRMED", reviewerLabel = "Eng", reviewedAt = 16_000L
            ),
            detectionSpec(
                sessionId = "s-eq-2", capturedAt = 15_000L, classId = 3, lat = 12.9717, lon = 77.5946,
                locationSource = "GPS"
            ),
            detectionSpec(
                sessionId = "s-eq-2", capturedAt = 15_000L, classId = 0, lat = 12.9716, lon = 77.5946,
                reviewStatus = "PENDING"
            )
        )

        val repoA = DemoInMemoryRepository()
        val repoB = DemoInMemoryRepository()
        val resA = repoA.seedFixtures(sessionsBatch, detectionsBatch)
        val resB = repoB.seedFixtures(sessionsBatch, detectionsBatch)

        assertEquals(resA, resB)
        assertEquals(repoA.getAllSessions().first(), repoB.getAllSessions().first())
        assertEquals(repoA.getAllEvents().first(), repoB.getAllEvents().first())
        assertEquals(repoA.getAllClusters().first(), repoB.getAllClusters().first())
        assertEquals(repoA.getAllReviewActions().first(), repoB.getAllReviewActions().first())
        val snapA = repoA.getFleetExportSnapshot()
        val snapB = repoB.getFleetExportSnapshot()
        assertEquals(snapA, snapB)
        assertEquals(
            ReportGeoJsonExporter.generateGeoJson(snapA.sessions, snapA.events, snapA.reviewActions, isDemo = true),
            ReportGeoJsonExporter.generateGeoJson(snapB.sessions, snapB.events, snapB.reviewActions, isDemo = true)
        )

        // Prior emitted StateFlow snapshots remain immutable after subsequent seedFixtures calls
        val sessionsSnap1 = repoA.getAllSessions().first()
        val eventsSnap1 = repoA.getAllEvents().first()
        val clustersSnap1 = repoA.getAllClusters().first()
        val actionsSnap1 = repoA.getAllReviewActions().first()
        assertEquals(2, sessionsSnap1.size)
        assertEquals(3, eventsSnap1.size)
        assertEquals(2, clustersSnap1.size)
        assertEquals(1, actionsSnap1.size)

        repoA.seedFixtures(
            sessions = listOf(sessionSpec("s-eq-3", startedAt = 25_000L, endedAt = 30_000L)),
            detections = listOf(
                detectionSpec(
                    sessionId = "s-eq-3", capturedAt = 26_000L, classId = 3, lat = 12.97165, lon = 77.59465,
                    reviewStatus = "CONFIRMED", reviewedAt = 27_000L
                )
            )
        )

        assertEquals(2, sessionsSnap1.size)
        assertEquals(3, eventsSnap1.size)
        assertEquals(listOf(1, 2, 2), eventsSnap1.map { it.observationCount })
        assertEquals(listOf(2, 1), clustersSnap1.map { it.eventCount })
        assertEquals(1, actionsSnap1.size)
        assertEquals(4, repoA.getAllEvents().first().size)
        assertEquals(3, repoA.getAllClusters().first().first { it.damageClass == "Pothole (D40)" }.eventCount)
        assertEquals(2, repoA.getAllReviewActions().first().size)
    }

    @Test
    fun concurrentRetirementWithSeedFixtures_eitherCommitsAtomicallyOrRejectsWithoutPartialState() = runBlocking {
        repeat(20) { round ->
            val repo = DemoInMemoryRepository()
            repo.seedFixtures(
                sessions = listOf(sessionSpec("s-init-$round", startedAt = 1_000L, endedAt = 2_000L)),
                detections = listOf(detectionSpec(eventId = 1L, sessionId = "s-init-$round", capturedAt = 1_500L))
            )

            val markRetiredReturned = AtomicBoolean(false)
            val emittedAfterRetire = AtomicBoolean(false)
            var latestSessions = repo.getAllSessions().first()
            var latestEvents = repo.getAllEvents().first()
            var latestClusters = repo.getAllClusters().first()
            var latestActions = repo.getAllReviewActions().first()

            val sCol = launch(Dispatchers.Unconfined) {
                repo.getAllSessions().collect {
                    if (markRetiredReturned.get()) emittedAfterRetire.set(true) else latestSessions = it
                }
            }
            val eCol = launch(Dispatchers.Unconfined) {
                repo.getAllEvents().collect {
                    if (markRetiredReturned.get()) emittedAfterRetire.set(true) else latestEvents = it
                }
            }
            val cCol = launch(Dispatchers.Unconfined) {
                repo.getAllClusters().collect {
                    if (markRetiredReturned.get()) emittedAfterRetire.set(true) else latestClusters = it
                }
            }
            val aCol = launch(Dispatchers.Unconfined) {
                repo.getAllReviewActions().collect {
                    if (markRetiredReturned.get()) emittedAfterRetire.set(true) else latestActions = it
                }
            }

            val ready = CountDownLatch(2)
            val go = CountDownLatch(1)
            val seeder = async(Dispatchers.Default) {
                ready.countDown()
                assertTrue(go.await(5, TimeUnit.SECONDS))
                runCatching {
                    repo.seedFixtures(
                        sessions = listOf(sessionSpec("s-race-$round", startedAt = 3_000L, endedAt = 4_000L)),
                        detections = listOf(
                            detectionSpec(
                                eventId = 2L, sessionId = "s-race-$round", capturedAt = 3_100L,
                                lat = 12.9717, lon = 77.5946, reviewStatus = "CONFIRMED", reviewedAt = 3_500L
                            ),
                            detectionSpec(
                                eventId = 3L, sessionId = "s-race-$round", capturedAt = 3_200L,
                                lat = 12.9800, lon = 77.6000, reviewStatus = "DISMISSED", reviewedAt = 3_600L
                            )
                        )
                    )
                }.exceptionOrNull()
            }
            val retirer = async(Dispatchers.Default) {
                ready.countDown()
                assertTrue(go.await(5, TimeUnit.SECONDS))
                repo.markRetired()
                markRetiredReturned.set(true)
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            val seedErr = seeder.await()
            retirer.await()
            sCol.cancel(); eCol.cancel(); cCol.cancel(); aCol.cancel()

            assertTrue("Unexpected error in round $round: $seedErr", seedErr == null || seedErr is DemoRepositoryRetiredException)
            assertFalse("StateFlow emitted after markRetired() returned in round $round", emittedAfterRetire.get())
            assertTrue(repo.isRetired())
            if (seedErr == null) {
                assertEquals(2, latestSessions.size)
                assertEquals(3, latestEvents.size)
                assertEquals(1, latestClusters.size)
                assertEquals(2, latestClusters.single().eventCount)
                assertEquals(2, latestActions.size)
            } else {
                assertEquals(listOf("s-init-$round"), latestSessions.map { it.sessionId })
                assertEquals(listOf(1L), latestEvents.map { it.eventId })
                assertEquals(1, latestClusters.size)
                assertEquals(1, latestClusters.single().eventCount)
                assertTrue(latestActions.isEmpty())
            }
        }
    }

    @Test
    fun preCancelledCaller_cannotMutateUncontendedRepositoryOrAdvanceCounters() = runBlocking {
        val repo = DemoInMemoryRepository()
        val sessionEmissions = mutableListOf<List<String>>()
        val eventEmissions = mutableListOf<Int>()
        val sCol = launch(Dispatchers.Unconfined) { repo.getAllSessions().collect { sessionEmissions += it.map { s -> s.sessionId } } }
        val eCol = launch(Dispatchers.Unconfined) { repo.getAllEvents().collect { eventEmissions += it.size } }

        val seedOutcome = CompletableDeferred<Throwable?>()
        val cancelledSeeder = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            seedOutcome.complete(
                runCatching {
                    repo.seedFixtures(
                        sessions = listOf(sessionSpec("s-precancel")),
                        detections = listOf(
                            detectionSpec(
                                sessionId = "s-precancel", capturedAt = 12_000L,
                                reviewStatus = "CONFIRMED", reviewedAt = 13_000L
                            )
                        )
                    )
                }.exceptionOrNull()
            )
        }
        cancelledSeeder.join()

        val startOutcome = CompletableDeferred<Throwable?>()
        val cancelledStarter = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            startOutcome.complete(runCatching { repo.startSession("V-PC", "R-PC", "CAMERA") }.exceptionOrNull())
        }
        cancelledStarter.join()

        val emptyRecordOutcome = CompletableDeferred<Throwable?>()
        val cancelledRecorder = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            emptyRecordOutcome.complete(runCatching { repo.recordDetections("missing", emptyList(), 1_000L) }.exceptionOrNull())
        }
        cancelledRecorder.join()

        sCol.cancel(); eCol.cancel()

        assertTrue(seedOutcome.await() is CancellationException)
        assertTrue(startOutcome.await() is CancellationException)
        assertTrue(emptyRecordOutcome.await() is CancellationException)
        assertNull(repo.getSessionById("s-precancel"))
        assertTrue(repo.getAllSessions().first().isEmpty())
        assertTrue(repo.getAllEvents().first().isEmpty())
        assertTrue(repo.getAllClusters().first().isEmpty())
        assertTrue(repo.getAllReviewActions().first().isEmpty())
        assertEquals(listOf(emptyList<String>()), sessionEmissions)
        assertEquals(listOf(0), eventEmissions)

        // Next valid insertion allocates IDs cleanly from 1L with no gaps
        val followUp = repo.seedFixtures(
            sessions = listOf(sessionSpec("s-valid")),
            detections = listOf(
                detectionSpec(
                    eventId = null, sessionId = "s-valid", capturedAt = 12_000L,
                    reviewStatus = "CONFIRMED", reviewedAt = 13_000L
                )
            )
        )
        assertEquals(listOf(1L), followUp.eventIds)
        assertEquals(1L, repo.getReviewActionsForEvent(1L).first().single().actionId)
    }

    @Test
    fun lockWaitCancellation_abortsContendedWaiterWithoutSideEffectsOrIdGaps_andAllowsSubsequentWaiterProgress() = runBlocking {
        val repo = DemoInMemoryRepository()
        val holderInCriticalSection = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val observedSessionBatches = mutableListOf<List<String>>()
        val observedEventIds = mutableListOf<List<Long>>()
        val observedClusterCounts = mutableListOf<Int>()
        val observedActionIds = mutableListOf<List<Long>>()

        val sCol = launch(Dispatchers.Unconfined) {
            repo.getAllSessions().collect { sessions ->
                val ids = sessions.map { it.sessionId }
                observedSessionBatches += ids
                if ("s-holder" in ids && holderInCriticalSection.count > 0L) {
                    holderInCriticalSection.countDown()
                    assertTrue(releaseHolder.await(5, TimeUnit.SECONDS))
                }
            }
        }
        val eCol = launch(Dispatchers.Unconfined) { repo.getAllEvents().collect { observedEventIds += it.map { e -> e.eventId } } }
        val cCol = launch(Dispatchers.Unconfined) { repo.getAllClusters().collect { observedClusterCounts += it.size } }
        val aCol = launch(Dispatchers.Unconfined) { repo.getAllReviewActions().collect { observedActionIds += it.map { a -> a.actionId } } }

        try {
            val holder = async(Dispatchers.IO) {
                repo.seedFixtures(
                    sessions = listOf(sessionSpec("s-holder", startedAt = 10_000L, endedAt = 20_000L)),
                    detections = listOf(
                        detectionSpec(
                            sessionId = "s-holder", capturedAt = 11_000L,
                            lat = 12.9716, lon = 77.5946, reviewStatus = "CONFIRMED", reviewedAt = 12_000L
                        )
                    )
                )
            }
            assertTrue("Holder did not enter critical section", holderInCriticalSection.await(5, TimeUnit.SECONDS))

            val enteredCancelledWaiter = CompletableDeferred<Unit>()
            val cancelledWaiterOutcome = CompletableDeferred<Result<DemoFixtureSeedResult>>()
            val cancelledWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
                enteredCancelledWaiter.complete(Unit)
                cancelledWaiterOutcome.complete(
                    runCatching {
                        repo.seedFixtures(
                            sessions = listOf(sessionSpec("s-cancelled-waiter", startedAt = 15_000L, endedAt = 25_000L)),
                            detections = listOf(
                                detectionSpec(
                                    sessionId = "s-cancelled-waiter", capturedAt = 16_000L,
                                    lat = 12.97165, lon = 77.59465, reviewStatus = "CONFIRMED", reviewedAt = 17_000L
                                )
                            )
                        )
                    }
                )
            }
            enteredCancelledWaiter.await()
            assertFalse("Cancelled waiter did not suspend on stateMutex", cancelledWaiterOutcome.isCompleted)

            val enteredActiveWaiter = CompletableDeferred<Unit>()
            val activeWaiterOutcome = CompletableDeferred<Result<DemoFixtureSeedResult>>()
            val activeWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
                enteredActiveWaiter.complete(Unit)
                activeWaiterOutcome.complete(
                    runCatching {
                        repo.seedFixtures(
                            sessions = listOf(sessionSpec("s-queued-waiter", startedAt = 20_000L, endedAt = 30_000L)),
                            detections = listOf(
                                detectionSpec(
                                    sessionId = "s-queued-waiter", capturedAt = 21_000L,
                                    lat = 12.9717, lon = 77.5946, reviewStatus = "CONFIRMED", reviewedAt = 22_000L
                                )
                            )
                        )
                    }
                )
            }
            enteredActiveWaiter.await()
            assertFalse("Active waiter did not suspend on stateMutex", activeWaiterOutcome.isCompleted)

            // Cancel the first waiter while still suspended on stateMutex, then release holder
            cancelledWaiter.cancel()
            releaseHolder.countDown()

            val holderResult = withTimeout(5_000L) { holder.await() }
            withTimeout(5_000L) { cancelledWaiter.join() }
            withTimeout(5_000L) { activeWaiter.join() }

            assertEquals(listOf(1L), holderResult.eventIds)
            assertTrue(cancelledWaiterOutcome.await().exceptionOrNull() is CancellationException)
            val activeResult = activeWaiterOutcome.await().getOrThrow()
            assertEquals(listOf(2L), activeResult.eventIds)
            assertEquals(1, activeResult.clusterCount)

            assertNull(repo.getSessionById("s-cancelled-waiter"))
            assertEquals(setOf("s-holder", "s-queued-waiter"), repo.getAllSessions().first().map { it.sessionId }.toSet())
            assertEquals(setOf(1L, 2L), repo.getAllEvents().first().map { it.eventId }.toSet())
            assertEquals(setOf(1L, 2L), repo.getAllReviewActions().first().map { it.actionId }.toSet())
            assertEquals(2, repo.getAllClusters().first().single().eventCount)
            assertTrue(observedSessionBatches.none { "s-cancelled-waiter" in it })
            assertEquals(listOf(emptyList(), listOf("s-holder"), listOf("s-queued-waiter", "s-holder")), observedSessionBatches)
            assertEquals(listOf(emptyList(), listOf(1L), listOf(2L, 1L)), observedEventIds)
            assertEquals(listOf(0, 1, 1), observedClusterCounts)
            assertEquals(listOf(emptyList(), listOf(1L), listOf(2L, 1L)), observedActionIds)

            // Next valid insertion allocates 3L / actionId 3L with zero gaps
            val nextResult = repo.seedFixtures(
                sessions = listOf(sessionSpec("s-after-waiter", startedAt = 35_000L, endedAt = 40_000L)),
                detections = listOf(
                    detectionSpec(
                        sessionId = "s-after-waiter", capturedAt = 36_000L,
                        reviewStatus = "CONFIRMED", reviewedAt = 37_000L
                    )
                )
            )
            assertEquals(listOf(3L), nextResult.eventIds)
            assertEquals(3L, repo.getReviewActionsForEvent(3L).first().single().actionId)
        } finally {
            releaseHolder.countDown()
            sCol.cancel(); eCol.cancel(); cCol.cancel(); aCol.cancel()
        }
    }

    @Test
    fun cancelledWaiterWithConcurrentRetirement_cannotBlockRetirementOrCommitAfterRetire() = runBlocking {
        val repo = DemoInMemoryRepository()
        val holderInCriticalSection = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val markRetiredReturned = AtomicBoolean(false)
        val emittedAfterRetire = AtomicBoolean(false)

        val sCol = launch(Dispatchers.Unconfined) {
            repo.getAllSessions().collect { sessions ->
                if (markRetiredReturned.get()) emittedAfterRetire.set(true)
                if (sessions.any { it.sessionId == "s-hold-ret" } && holderInCriticalSection.count > 0L) {
                    holderInCriticalSection.countDown()
                    assertTrue(releaseHolder.await(5, TimeUnit.SECONDS))
                }
            }
        }
        val eCol = launch(Dispatchers.Unconfined) { repo.getAllEvents().collect { if (markRetiredReturned.get()) emittedAfterRetire.set(true) } }
        val cCol = launch(Dispatchers.Unconfined) { repo.getAllClusters().collect { if (markRetiredReturned.get()) emittedAfterRetire.set(true) } }
        val aCol = launch(Dispatchers.Unconfined) { repo.getAllReviewActions().collect { if (markRetiredReturned.get()) emittedAfterRetire.set(true) } }

        try {
            val holder = async(Dispatchers.IO) {
                repo.seedFixtures(
                    sessions = listOf(sessionSpec("s-hold-ret", startedAt = 10_000L, endedAt = 20_000L)),
                    detections = listOf(
                        detectionSpec(
                            sessionId = "s-hold-ret", capturedAt = 11_000L,
                            reviewStatus = "CONFIRMED", reviewedAt = 12_000L
                        )
                    )
                )
            }
            assertTrue(holderInCriticalSection.await(5, TimeUnit.SECONDS))

            val enteredCancelledWaiter = CompletableDeferred<Unit>()
            val cancelledWaiterOutcome = CompletableDeferred<Throwable?>()
            val cancelledWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
                enteredCancelledWaiter.complete(Unit)
                cancelledWaiterOutcome.complete(
                    runCatching {
                        repo.seedFixtures(
                            sessions = listOf(sessionSpec("s-cancel-ret", startedAt = 20_000L, endedAt = 30_000L)),
                            detections = listOf(
                                detectionSpec(
                                    sessionId = "s-cancel-ret", capturedAt = 21_000L,
                                    reviewStatus = "CONFIRMED", reviewedAt = 22_000L
                                )
                            )
                        )
                    }.exceptionOrNull()
                )
            }
            enteredCancelledWaiter.await()
            assertFalse(cancelledWaiterOutcome.isCompleted)
            cancelledWaiter.cancel()

            val retireEntered = CountDownLatch(1)
            val retirer = async(Dispatchers.IO) {
                retireEntered.countDown()
                repo.markRetired()
                markRetiredReturned.set(true)
            }
            assertTrue(retireEntered.await(5, TimeUnit.SECONDS))
            assertFalse("markRetired must wait for in-flight runIfActive holder", markRetiredReturned.get())

            releaseHolder.countDown()
            val holderResult = withTimeout(5_000L) { holder.await() }
            withTimeout(5_000L) { retirer.await() }
            withTimeout(5_000L) { cancelledWaiter.join() }

            assertEquals(listOf(1L), holderResult.eventIds)
            assertTrue(cancelledWaiterOutcome.await() is CancellationException)
            assertTrue(markRetiredReturned.get())
            assertTrue(repo.isRetired())
            assertFalse("No StateFlow emission may occur after markRetired() returns", emittedAfterRetire.get())
            assertTrue(runCatching { repo.seedFixtures(sessions = listOf(sessionSpec("s-post-ret"))) }.exceptionOrNull() is DemoRepositoryRetiredException)
        } finally {
            releaseHolder.countDown()
            sCol.cancel(); eCol.cancel(); cCol.cancel(); aCol.cancel()
        }
    }

    @Test
    fun cancelledFlowCollector_doesNotCollectAndGuardedFlowDoesNotBlockOnActiveWriter() = runBlocking {
        val repo = DemoInMemoryRepository()
        val flows: List<Flow<*>> = listOf(
            repo.totalSessions,
            repo.totalHazards,
            repo.totalPotholes,
            repo.pendingReviews,
            repo.getAllSessions(),
            repo.getAllEvents(),
            repo.getAllClusters(),
            repo.getAllReviewActions()
        )
        for (flow in flows) {
            val outcome = CompletableDeferred<Throwable?>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                outcome.complete(runCatching { flow.first() }.exceptionOrNull())
            }
            collector.join()
            assertTrue("Expected CancellationException for pre-cancelled collector", outcome.await() is CancellationException)
        }

        // Verify guardedFlow does not block on synchronized(lifecycle.lock) while a writer holds the critical section
        val holderInCriticalSection = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val sCol = launch(Dispatchers.Unconfined) {
            repo.getAllSessions().collect { sessions ->
                if (sessions.any { it.sessionId == "s-flow-hold" } && holderInCriticalSection.count > 0L) {
                    holderInCriticalSection.countDown()
                    assertTrue(releaseHolder.await(5, TimeUnit.SECONDS))
                }
            }
        }
        try {
            val holder = async(Dispatchers.IO) {
                repo.seedFixtures(sessions = listOf(sessionSpec("s-flow-hold", startedAt = 1_000L, endedAt = 2_000L)))
            }
            assertTrue(holderInCriticalSection.await(5, TimeUnit.SECONDS))
            val nonBlockingSnapshot = withTimeout(2_000L) { repo.getAllSessions().first() }
            assertEquals(listOf("s-flow-hold"), nonBlockingSnapshot.map { it.sessionId })
            releaseHolder.countDown()
            withTimeout(5_000L) { holder.await() }
        } finally {
            releaseHolder.countDown()
            sCol.cancel()
        }

        // Retired repo still rejects active collector with DemoRepositoryRetiredException, while cancelled collector throws CancellationException
        repo.markRetired()
        assertTrue(runCatching { repo.getAllSessions().first() }.exceptionOrNull() is DemoRepositoryRetiredException)
        val retiredCancelledOutcome = CompletableDeferred<Throwable?>()
        val retiredCancelledJob = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            retiredCancelledOutcome.complete(runCatching { repo.getAllSessions().first() }.exceptionOrNull())
        }
        retiredCancelledJob.join()
        assertTrue(retiredCancelledOutcome.await() is CancellationException)
    }

    private class NoOpLiveSessionDao : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override fun getTotalSessionsCount(): Flow<Int> = MutableStateFlow(0)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class FakeLiveEventDao(val events: MutableStateFlow<List<DetectionEventEntity>>) : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity) = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = events
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events.value
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = events
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = events
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = events.map { l -> l.firstOrNull { it.eventId == eventId } }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = events.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = events.map { l -> l.count { it.reviewStatus != ReviewStatus.DISMISSED.name } }
        override fun getPotholesCount(): Flow<Int> = events.map { l -> l.count { it.effectiveClassId == 3 && it.reviewStatus != ReviewStatus.DISMISSED.name } }
        override fun getPendingReviewCount(): Flow<Int> = events.map { l -> l.count { it.reviewStatus == ReviewStatus.PENDING.name } }
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = events.value.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class FakeLiveClusterDao(val clusters: MutableStateFlow<List<HazardClusterEntity>>) : HazardClusterDao {
        override suspend fun insertCluster(cluster: HazardClusterEntity) = 1L
        override suspend fun updateCluster(cluster: HazardClusterEntity) = Unit
        override fun getAllClusters(): Flow<List<HazardClusterEntity>> = clusters
        override suspend fun getAllClustersOnce(): List<HazardClusterEntity> = clusters.value
        override suspend fun getClusterById(clusterId: Long): HazardClusterEntity? = clusters.value.firstOrNull { it.clusterId == clusterId }
        override fun getClustersByClass(damageClass: String): Flow<List<HazardClusterEntity>> = clusters
        override suspend fun deleteClusterById(clusterId: Long) = Unit
        override suspend fun deleteAllClusters() { clusters.value = emptyList() }
    }
}
