package no.entur.servicelinker.service

import kotlinx.coroutines.CancellationException
import no.entur.servicelinker.model.DirectProcessingResult
import no.entur.servicelinker.model.ExistingSlijpInfo
import no.entur.servicelinker.model.ProcessedDataset
import no.entur.servicelinker.model.RoutedPair
import no.entur.servicelinker.model.StationPair
import no.entur.servicelinker.model.StopPoint
import no.entur.servicelinker.model.TransportMode
import no.entur.servicelinker.plugins.MetadataExtractor
import no.entur.servicelinker.plugins.RawPairRef
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Service
class ServiceLinkProducerService(
    private val gcsService: GcsService,
    private val netexProcessor: NetexProcessor,
    private val osrmService: OSRMService,
    private val nsrService: NsrService,
    private val metadataExtractor: MetadataExtractor,
    @Value("\${gcs.bucket.output}") private val outputBucket: String,
) {
    private val logger = LoggerFactory.getLogger(ServiceLinkProducerService::class.java)

    suspend fun processDataset(
        inputBucket: String,
        objectName: String,
        modesFilter: Set<String>? = null,
    ): Int {
        MDC.put("stage", "processing/download")
        logger.info("Processing dataset: gs://{}/{}, modesFilter={}", inputBucket, objectName, modesFilter)

        val data = gcsService.downloadFile(inputBucket, objectName)

        val isZip =
            data.size >= 4 && data[0] == 0x50.toByte() && data[1] == 0x4B.toByte() &&
                data[2] == 0x03.toByte() && data[3] == 0x04.toByte()

        if (modesFilter != null && modesFilter.isEmpty()) {
            logger.info("ServiceLinkModes is empty — skipping service link generation for {}", objectName)
            MDC.put("stage", "processing/upload")
            gcsService.uploadFile(data, outputBucket, objectName, if (isZip) "application/zip" else "application/xml")
            return 0
        }

        MDC.put("stage", "processing/parse")
        val processed =
            if (isZip || objectName.endsWith(".zip", ignoreCase = true)) {
                processZipArchive(data, modesFilter)
            } else {
                processSingleXml(data, modesFilter)
            }

        MDC.put("stage", "processing/upload")
        gcsService.uploadFile(
            processed.outputBytes,
            outputBucket,
            objectName,
            if (isZip) "application/zip" else "application/xml",
        )

        logger.info(
            "Dataset processing complete. Added {} ServiceLinks total. Output: gs://{}/{}",
            processed.addedCount,
            outputBucket,
            objectName,
        )
        return processed.addedCount
    }

    suspend fun processZipDirectly(
        zipData: ByteArray,
        modesFilter: Set<String>? = null,
        limit: Int? = null,
    ): ProcessedDataset = processZipArchive(zipData, modesFilter, limit)

    private suspend fun processZipArchive(
        zipData: ByteArray,
        modesFilter: Set<String>? = null,
        limit: Int? = null,
    ): ProcessedDataset {
        // Metadata extraction: stream each XML entry through the extractor individually. Per-file
        // error isolation (one malformed entry should not abort the archive) + bounded memory
        // (one entry's parse state at a time) + preserved ZIP iteration order for firstXmlFile.
        MDC.put("stage", "processing/parse")
        val allStopPoints = mutableMapOf<String, StopPoint>()
        val allStopAssignments = mutableMapOf<String, String>()
        val stopDeclarationFile = mutableMapOf<String, String>() // stopId → filename
        val stopVersions = mutableMapOf<String, String>() // stopId → version from declaration
        val existingServiceLinksGlobal = mutableMapOf<String, String>()
        val pairKeyByServiceLinkIdGlobal = mutableMapOf<String, String>()
        val rawPairRefs = linkedMapOf<String, RawPairRef>()
        var firstXmlFile: String? = null

        val jpStopSequencesByFile = mutableMapOf<String, Map<String, List<String>>>()
        val jpModeMapGlobal = mutableMapOf<String, TransportMode?>()
        val existingSlijpByFile = mutableMapOf<String, Map<String, List<ExistingSlijpInfo>>>()
        val declaredStopIdsByFile = mutableMapOf<String, Set<String>>()

        ZipInputStream(ByteArrayInputStream(zipData)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".xml", ignoreCase = true)) {
                    if (firstXmlFile == null) firstXmlFile = entry.name
                    val entryBytes = zis.readBytes()
                    try {
                        val doc = metadataExtractor.extract(entry.name, entryBytes)
                        allStopPoints.putAll(doc.stopPoints.associateBy { it.id })
                        allStopAssignments.putAll(doc.assignments)
                        logger.debug(
                            "Metadata extraction {}: {} ScheduledStopPoint IDs declared, {} with inline coords",
                            entry.name,
                            doc.stopIdsAndVersions.size,
                            doc.stopPoints.size,
                        )
                        doc.stopIdsAndVersions.forEach { (id, version) ->
                            stopDeclarationFile[id] = entry.name
                            stopVersions[id] = version
                        }
                        existingServiceLinksGlobal.putAll(doc.existingServiceLinks)
                        pairKeyByServiceLinkIdGlobal.putAll(doc.pairKeyByServiceLinkId)
                        doc.rawPairRefs().forEach { (k, v) -> rawPairRefs.putIfAbsent(k, v) }

                        jpStopSequencesByFile[entry.name] = doc.stopSequences
                        jpModeMapGlobal.putAll(doc.jpModeMap)
                        existingSlijpByFile[entry.name] = doc.existingSlijp
                        declaredStopIdsByFile[entry.name] = doc.stopIdsAndVersions.keys
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Metadata extraction failed for ${entry.name}: ${e.message}")
                    }
                }
                entry = zis.nextEntry
            }
        }

        // Enrich: resolve coordinates via NSR for stops with an assignment but no inline coordinates,
        // limited to endpoints of pairs that still need a ServiceLink
        MDC.put("stage", "processing/enrich")
        val enrichment =
            enrichStopPointsViaNsr(
                allStopPoints,
                allStopAssignments,
                stopRefsOfUnlinkedPairs(rawPairRefs, existingServiceLinksGlobal),
                stopVersions,
            )
        val enrichedStopPoints = enrichment.stopPoints

        logger.info(
            "ZIP pass 1: ${allStopPoints.size} stops, " +
                "${enrichedStopPoints.size - allStopPoints.size} enriched via NSR, " +
                "${allStopAssignments.size} assignments, ${rawPairRefs.size} raw JP pairs",
        )

        // Resolve raw pair refs to StationPairs using enriched stop coordinates, skipping existing links
        val allNeededPairs =
            rawPairRefs
                .filterKeys { it !in existingServiceLinksGlobal }
                .mapNotNull { (pairKey, ref) ->
                    val from = enrichedStopPoints[ref.fromRef]
                    val to = enrichedStopPoints[ref.toRef]
                    if (from != null && to != null) pairKey to StationPair(from, to, ref.mode) else null
                }.toMap()

        logger.info("ZIP planning: ${allNeededPairs.size} pairs need new service links")

        // ROUTE all pairs via OSRM globally
        MDC.put("stage", "processing/route")
        val allServiceLinks = existingServiceLinksGlobal.toMutableMap()
        val routedPairs = netexProcessor.routePairs(allNeededPairs, modesFilter, limit)
        for ((pairKey, routed) in routedPairs) {
            allServiceLinks[pairKey] = NetexProcessor.computeServiceLinkId(routed.stationPair)
        }

        logger.info("ZIP routing: ${routedPairs.size} new service links routed")

        // Integrity check: every consecutive pair in every JP must have a resolvable ServiceLink.
        // Pass the enriched stop set and all assignments so the error message can name quay refs.
        val allJpStopSequences = jpStopSequencesByFile.values.flatMap { it.entries }.associate { it.toPair() }

        NetexProcessor.warnOnPairModeConflicts(
            logger,
            NetexProcessor.detectPairModeConflicts(allJpStopSequences, jpModeMapGlobal),
        )

        NetexProcessor.checkJourneyPatternIntegrity(
            allJpStopSequences,
            allServiceLinks,
            enrichedStopPoints,
            allStopAssignments,
            enrichment.transientlyUnresolvedQuays,
        )

        // Assign each ServiceLink to the file that declares its from-stop's ScheduledStopPoint.
        val serviceLinksByFile = mutableMapOf<String, MutableList<Pair<String, RoutedPair>>>()
        for ((pairKey, routed) in routedPairs) {
            val pair = routed.stationPair
            val targetFile =
                stopDeclarationFile[pair.from.id]
                    ?: stopDeclarationFile[pair.to.id]
                    ?: firstXmlFile
                    ?: continue
            serviceLinksByFile.getOrPut(targetFile) { mutableListOf() }.add(pairKey to routed)
        }

        // WRITING PASS: stream through ZIP, applying StAX transformation per XML file
        MDC.put("stage", "processing/inject")
        val outputBuffer = ByteArrayOutputStream()
        var totalAdded = 0

        ZipInputStream(ByteArrayInputStream(zipData)).use { zis ->
            ZipOutputStream(outputBuffer).use { zos ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (Thread.interrupted()) throw InterruptedException("Processing cancelled")
                    val entryData = zis.readBytes()
                    if (!entry.isDirectory && entry.name.endsWith(".xml", ignoreCase = true)) {
                        val serviceLinksForFile = serviceLinksByFile[entry.name] ?: emptyList()
                        logger.info(
                            "Processing XML entry: {} ({} bytes, {} links to inject)",
                            entry.name,
                            entryData.size,
                            serviceLinksForFile.size,
                        )
                        val entryStart = System.currentTimeMillis()

                        val plan =
                            netexProcessor.buildZipInjectionPlan(
                                newServiceLinksForThisDoc = serviceLinksForFile,
                                allServiceLinks = allServiceLinks,
                                pairKeyByServiceLinkId = pairKeyByServiceLinkIdGlobal,
                                jpStopSequences = jpStopSequencesByFile[entry.name] ?: emptyMap(),
                                existingSlijpEntries = existingSlijpByFile[entry.name] ?: emptyMap(),
                                declaredStopIds = declaredStopIdsByFile[entry.name] ?: emptySet(),
                            )
                        val processedXml = netexProcessor.applyPlan(entryData, plan)
                        val addedCount = serviceLinksForFile.size

                        val entryMs = System.currentTimeMillis() - entryStart
                        logger.info(
                            "Completed XML entry: {} in {}ms ({} bytes out, {} links added)",
                            entry.name,
                            entryMs,
                            processedXml.size,
                            addedCount,
                        )
                        totalAdded += addedCount
                        zos.putNextEntry(ZipEntry(entry.name))
                        zos.write(processedXml)
                    } else {
                        zos.putNextEntry(ZipEntry(entry.name))
                        zos.write(entryData)
                    }
                    zos.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }

        return ProcessedDataset(outputBuffer.toByteArray(), totalAdded)
    }

    private suspend fun processSingleXml(
        xmlData: ByteArray,
        modesFilter: Set<String>? = null,
        limit: Int? = null,
    ): ProcessedDataset {
        val enrichment = extractAndEnrichStops(xmlData)
        return netexProcessor.processNetexFile(
            xmlData,
            enrichment.stopPoints,
            modesFilter,
            limit,
            enrichment.transientlyUnresolvedQuays,
        )
    }

    suspend fun processXmlContentDirectly(
        xmlContent: String,
        filename: String,
        modesFilter: Set<String>? = null,
        limit: Int? = null,
    ): DirectProcessingResult =
        try {
            logger.info("Starting direct ServiceLink production for XML content: $filename")
            val xmlData = xmlContent.toByteArray(Charsets.UTF_8)
            val enrichment = extractAndEnrichStops(xmlData)
            val (processedXml, addedCount) =
                netexProcessor.processNetexFile(
                    xmlData,
                    enrichment.stopPoints,
                    modesFilter,
                    limit,
                    enrichment.transientlyUnresolvedQuays,
                )
            logger.info("Successfully processed XML content. Added $addedCount ServiceLinks for file: $filename")
            DirectProcessingResult(
                success = true,
                processedXml = String(processedXml, Charsets.UTF_8),
                addedServiceLinksCount = addedCount,
            )
        } catch (e: Exception) {
            logger.error("Error processing XML content directly: $filename", e)
            DirectProcessingResult(
                success = false,
                processedXml = null,
                addedServiceLinksCount = 0,
                errorMessage = "Processing error: ${e.message}",
            )
        }

    /** Enriched stops plus the quays whose NSR lookup failed transiently (see [NsrLookupResult]). */
    private data class Enrichment(
        val stopPoints: Map<String, StopPoint>,
        val transientlyUnresolvedQuays: Set<String>,
    )

    private suspend fun extractAndEnrichStops(xmlData: ByteArray): Enrichment =
        try {
            val doc = metadataExtractor.extract(NetexProcessor.SINGLE_DOC_NAME, xmlData)
            val stops = doc.stopPoints.associateBy { it.id }
            enrichStopPointsViaNsr(stops, doc.assignments, stopRefsOfUnlinkedPairs(doc.rawPairRefs(), doc.existingServiceLinks))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to extract/enrich stops for NSR lookup: ${e.message}")
            Enrichment(emptyMap(), emptySet())
        }

    /**
     * Stop refs that are an endpoint of at least one pair without an existing ServiceLink. Only
     * these need coordinates. Mode-filtered pairs are included on purpose: they still get a
     * straight-line ServiceLink (see [NetexProcessor.routePairs]), which needs both endpoints.
     */
    private fun stopRefsOfUnlinkedPairs(
        rawPairRefs: Map<String, RawPairRef>,
        existingServiceLinks: Map<String, String>,
    ): Set<String> =
        buildSet {
            for ((pairKey, ref) in rawPairRefs) {
                if (pairKey !in existingServiceLinks) {
                    add(ref.fromRef)
                    add(ref.toRef)
                }
            }
        }

    private suspend fun enrichStopPointsViaNsr(
        stopPoints: Map<String, StopPoint>,
        stopAssignments: Map<String, String>,
        neededStopRefs: Set<String>,
        stopVersions: Map<String, String> = emptyMap(),
    ): Enrichment {
        val enriched = stopPoints.toMutableMap()

        val withoutCoordinates = stopAssignments.filterKeys { it !in enriched }
        val toLookup = withoutCoordinates.filterKeys { it in neededStopRefs }
        if (toLookup.size < withoutCoordinates.size) {
            logger.info(
                "NSR enrichment: skipping {} stops with no pair needing a new ServiceLink",
                withoutCoordinates.size - toLookup.size,
            )
        }
        if (toLookup.isEmpty()) return Enrichment(enriched, emptySet())

        val lookup = nsrService.lookupQuayCoordinates(toLookup.values)
        val coordsByQuay = lookup.coordinates

        var resolved = 0
        var failed = 0
        for ((stopPointRef, quayRef) in toLookup) {
            val coord = coordsByQuay[quayRef]
            if (coord != null) {
                enriched[stopPointRef] =
                    StopPoint(
                        id = stopPointRef,
                        name = null,
                        coordinate = coord,
                        transportMode = null,
                        version = stopVersions[stopPointRef],
                    )
                resolved++
            } else {
                // Per-stop detail is at DEBUG to avoid drowning the aggregate summary below at INFO.
                // Affected quay refs are surfaced via the integrity-check error message on failure.
                logger.debug("Could not resolve coordinates for stop {} via NSR quay {}", stopPointRef, quayRef)
                failed++
            }
        }
        logger.info(
            "NSR enrichment: {} stops resolved, {} stops failed ({} of them transiently) (of {} needing lookup)",
            resolved,
            failed,
            lookup.transientFailures.size,
            toLookup.size,
        )
        return Enrichment(enriched, lookup.transientFailures)
    }

    fun getRoutingCacheStatistics(): Map<String, Any> =
        mapOf(
            "cacheSize" to osrmService.getCacheSize(),
            "timestamp" to System.currentTimeMillis(),
        )

    fun clearRoutingCache() {
        osrmService.clearCache()
        logger.info("Routing cache cleared")
    }
}
