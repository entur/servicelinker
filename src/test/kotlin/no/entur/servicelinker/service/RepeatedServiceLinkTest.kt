package no.entur.servicelinker.service

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import no.entur.servicelinker.model.Coordinate
import no.entur.servicelinker.model.ExistingSlijpInfo
import no.entur.servicelinker.model.OSRMRoute
import no.entur.servicelinker.model.SlijpEntry
import no.entur.servicelinker.plugins.MetadataExtractor
import no.entur.servicelinker.util.PolylineEncoding
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.test.assertEquals

/**
 * A JourneyPattern that runs over the same ServiceLink more than once must keep one
 * ServiceLinkInJourneyPattern per occurrence, each with a unique id (issue #85).
 */
class RepeatedServiceLinkTest {
    private lateinit var gcsService: GcsService
    private lateinit var netexProcessor: NetexProcessor
    private lateinit var producer: ServiceLinkProducerService

    @BeforeEach
    fun setup() {
        val osrmService = mockk<OSRMService>(relaxed = true)
        gcsService = mockk(relaxed = true)
        netexProcessor = NetexProcessor(osrmService, MetadataExtractor(), ServicelinkerMetrics(SimpleMeterRegistry()))
        producer =
            ServiceLinkProducerService(
                gcsService,
                netexProcessor,
                osrmService,
                mockk(relaxed = true),
                MetadataExtractor(),
                "test-output",
            )
        coEvery { osrmService.calculateRoute(any(), any(), any()) } returns
            OSRMRoute(
                distance = 15000.0,
                duration = 1200.0,
                geometry = PolylineEncoding.encode(listOf(Coordinate(59.9139, 10.7522), Coordinate(60.1450, 11.1740))),
            )
    }

    @Test
    fun `single XML keeps one entry per repeated link`() =
        runTest {
            // JP2 needs a new ServiceLink, so the single-XML path rewrites the file.
            assertRepeatedLinksHandled(processDataset("test.xml", fixture()))
        }

    @Test
    fun `ZIP keeps one entry per repeated link`() =
        runTest {
            val out = processDataset("test.zip", zip("line.xml" to fixture()))
            assertRepeatedLinksHandled(unzip(out).getValue("line.xml"))
        }

    @Test
    fun `ZIP keeps one entry per repeated link when ServiceLinks are in the shared file`() =
        runTest {
            // Production layout. JP2 is left out, so no ServiceLink is added, but the ZIP path still
            // rebuilds every linksInSequence.
            val shared = withoutElements(fixture(), "journeyPatterns")
            val line = withoutElements(fixture(), "scheduledStopPoints", "serviceLinks", "JP2")
            val out = processDataset("test.zip", zip("_shared.xml" to shared, "line.xml" to line))
            assertRepeatedLinksHandled(unzip(out).getValue("line.xml"))
        }

    @Test
    fun `buildInjectionPlan uses each existing entry once, in order`() {
        val links =
            plan(
                stops = listOf("A", "B", "C", "A", "B"),
                existing = listOf(slijp(4, "SL:A-B"), slijp(2, "SL:B-C"), slijp(3, "SL:C-A"), slijp(1, "SL:A-B")),
            )
        assertEquals(listOf(id(1), id(2), id(3), id(4)), links.map { it.id })
    }

    @Test
    fun `buildInjectionPlan keeps a provider id at its order when an earlier repeat has no entry`() {
        val links =
            plan(
                stops = listOf("A", "B", "C", "A", "B"),
                existing = listOf(slijp(2, "SL:B-C"), slijp(3, "SL:C-A"), slijp(4, "SL:A-B")),
            )
        assertEquals(listOf(id("A_to_B"), id(2), id(3), id(4)), links.map { it.id })
    }

    @Test
    fun `buildInjectionPlan does not reuse a provider id for a generated one`() {
        // Provider ids that have the generated form, as in output from an earlier servicelinker run.
        val links =
            plan(
                stops = listOf("A", "B", "C", "A", "B"),
                existing = listOf(slijp(2, "SL:B-C", id = id("A_to_B")), slijp(3, "SL:C-A", id = id("A_to_B_4"))),
            )
        assertEquals(listOf(id("A_to_B_1"), id("A_to_B"), id("A_to_B_4"), id("A_to_B_4_4")), links.map { it.id })
    }

    @Test
    fun `buildInjectionPlan keeps the ServiceLinkRef of an entry without id`() {
        val jp = "TST:JourneyPattern:JP1"
        val entry = ExistingSlijpInfo(id = null, version = "1", order = 1, serviceLinkRef = "SL:A-B-alt", serviceLinkRefVersion = "3")
        val links =
            netexProcessor
                .buildInjectionPlan(
                    newServiceLinkData = emptyMap(),
                    allServiceLinks = mapOf("A_B" to "SL:A-B"),
                    pairKeyByServiceLinkId = mapOf("SL:A-B" to "A_B", "SL:A-B-alt" to "A_B"),
                    jpStopSequences = mapOf(jp to listOf("A", "B")),
                    existingSlijpEntries = mapOf(jp to listOf(entry)),
                    declaredStopIds = emptySet(),
                ).journeyPatternLinks
                .getValue(jp)
        assertEquals(listOf(SlijpEntry(id("A_to_B"), "1", 1, "SL:A-B-alt", "3")), links)
    }

    private fun id(suffix: Any) = "TST:ServiceLinkInJourneyPattern:JP1_$suffix"

    private fun slijp(
        order: Int,
        serviceLinkRef: String,
        id: String = id(order),
    ) = ExistingSlijpInfo(id = id, version = "1", order = order, serviceLinkRef = serviceLinkRef, serviceLinkRefVersion = null)

    private fun plan(
        stops: List<String>,
        existing: List<ExistingSlijpInfo>,
    ): List<SlijpEntry> {
        val jp = "TST:JourneyPattern:JP1"
        val serviceLinks = mapOf("A_B" to "SL:A-B", "B_C" to "SL:B-C", "C_A" to "SL:C-A")
        return netexProcessor
            .buildInjectionPlan(
                newServiceLinkData = emptyMap(),
                allServiceLinks = serviceLinks,
                pairKeyByServiceLinkId = serviceLinks.entries.associate { (pair, id) -> id to pair },
                jpStopSequences = mapOf(jp to stops),
                existingSlijpEntries = mapOf(jp to existing),
                declaredStopIds = emptySet(),
            ).journeyPatternLinks
            .getValue(jp)
    }

    private suspend fun processDataset(
        objectName: String,
        input: ByteArray,
    ): ByteArray {
        var uploaded: ByteArray? = null
        coEvery { gcsService.downloadFile("bucket", objectName) } returns input
        coEvery { gcsService.uploadFile(any<ByteArray>(), any<String>(), any<String>(), any()) } answers { uploaded = firstArg() }
        producer.processDataset("bucket", objectName)
        return requireNotNull(uploaded) { "nothing uploaded" }
    }

    private fun assertRepeatedLinksHandled(xml: ByteArray) {
        val links = slijpsByJourneyPattern(xml)

        assertEquals(
            listOf(
                Slijp("TST:ServiceLinkInJourneyPattern:JP1_1", 1, "TST:ServiceLink:A-B"),
                Slijp("TST:ServiceLinkInJourneyPattern:JP1_2", 2, "TST:ServiceLink:B-C"),
                Slijp("TST:ServiceLinkInJourneyPattern:JP1_3", 3, "TST:ServiceLink:C-A"),
                Slijp("TST:ServiceLinkInJourneyPattern:JP1_4", 4, "TST:ServiceLink:A-B"),
            ),
            links.getValue("TST:JourneyPattern:JP1"),
            "JP1: provider ids kept, one per occurrence",
        )
        assertEquals(
            listOf(
                "TST:ServiceLinkInJourneyPattern:JP3_A_to_B",
                "TST:ServiceLinkInJourneyPattern:JP3_B_to_C",
                "TST:ServiceLinkInJourneyPattern:JP3_C_to_A",
                "TST:ServiceLinkInJourneyPattern:JP3_A_to_B_4",
            ),
            links.getValue("TST:JourneyPattern:JP3").map { it.id },
            "JP3: a repeated generated id gets the order as suffix",
        )
        assertEquals(
            listOf(Slijp("TST:ServiceLinkInJourneyPattern:JP4_1", 1, "TST:ServiceLink:A-B-alt")),
            links.getValue("TST:JourneyPattern:JP4"),
            "JP4: the provider's choice between two ServiceLinks for one stop pair is kept",
        )
        val ids = links.values.flatten().map { it.id }
        assertEquals(ids.distinct(), ids, "ServiceLinkInJourneyPattern ids must be unique")
    }

    private data class Slijp(
        val id: String,
        val order: Int,
        val serviceLinkRef: String,
    )

    private fun slijpsByJourneyPattern(xml: ByteArray): Map<String, List<Slijp>> {
        val doc = documentBuilder().parse(ByteArrayInputStream(xml))
        val jps = doc.getElementsByTagNameNS("*", "JourneyPattern")
        return (0 until jps.length).associate { i ->
            val jp = jps.item(i) as Element
            val slijps = jp.getElementsByTagNameNS("*", "ServiceLinkInJourneyPattern")
            jp.getAttribute("id") to
                (0 until slijps.length).map { j ->
                    val slijp = slijps.item(j) as Element
                    val ref = slijp.getElementsByTagNameNS("*", "ServiceLinkRef").item(0) as Element
                    Slijp(slijp.getAttribute("id"), slijp.getAttribute("order").toInt(), ref.getAttribute("ref"))
                }
        }
    }

    /** The fixture without the given elements, matched by element name or by JourneyPattern local id. */
    private fun withoutElements(
        xml: ByteArray,
        vararg names: String,
    ): ByteArray {
        val doc = documentBuilder().parse(ByteArrayInputStream(xml))
        val all = doc.getElementsByTagNameNS("*", "*")
        (0 until all.length)
            .map { all.item(it) as Element }
            .filter { it.localName in names || it.getAttribute("id").substringAfterLast(":") in names }
            .forEach { it.parentNode.removeChild(it) }
        val out = ByteArrayOutputStream()
        TransformerFactory.newInstance().newTransformer().transform(DOMSource(doc), StreamResult(out))
        return out.toByteArray()
    }

    private fun documentBuilder() = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()

    private fun fixture(): ByteArray = ClassPathResource("sample-netex-repeated-link.xml").inputStream.readBytes()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val out = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                out[entry.name] = zis.readBytes()
                entry = zis.nextEntry
            }
        }
        return out
    }
}
