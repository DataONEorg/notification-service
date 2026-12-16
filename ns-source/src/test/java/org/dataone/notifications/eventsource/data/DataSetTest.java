package org.dataone.notifications.eventsource.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.commons.configuration2.MapConfiguration;
import org.apache.solr.client.solrj.util.ClientUtils;
import org.dataone.notifications.NsConfig;
import org.dataone.notifications.event.LastModificationTimes;
import org.dataone.notifications.eventsource.SubscriptionProcessor;
import org.dataone.notifications.eventsource.data.solr.SolrQueryClient;
import org.dataone.notifications.exception.IgnoredResourceTypeException;
import org.dataone.notifications.exception.UnsupportedResourceTypeException;
import org.dataone.notifications.resource.SubscriptionResourceType;
import org.dataone.notifications.util.HttpUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The JUnit tests for the DataSet class
 */
public class DataSetTest {
    private static final String ORE = "http://www.openarchives.org/ore/terms";
    private static final String PORTAL_1_0_0 = "https://purl.dataone.org/portals-1.0.0";
    private static final String PORTAL_1_1_0 = "https://purl.dataone.org/portals-1.1.0";
    private static final List<String> RESOURCE_MAP_LIST = List.of("urn:uuid:abc");

    @Test
    void constructor_rejectsMissingDatasetSolrUrl() {
        try (MockedStatic<NsConfig> config = mockStatic(NsConfig.class)) {
            config.when(NsConfig::getConfig).thenReturn(new MapConfiguration(Map.of()));
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                                                           DataSet::new);
            assertEquals("ns.source.eventSources.dataset.solrQueryUrl is required",
                         failure.getMessage());
        }
    }

    @Test
    void main_closesDataSetAfterPoll() throws Exception {
        try (MockedConstruction<DataSet> dataSets = mockConstruction(DataSet.class)) {
            DataSet.main(new String[0]);

            DataSet dataSet = dataSets.constructed().getFirst();
            verify(dataSet).poll();
            verify(dataSet).close();
        }
    }

    @Test
    void main_closesDataSetAndPreservesPollFailure() throws Exception {
        IOException failure = new IOException("poll failed");
        IOException closeFailure = new IOException("close failed");
        try (MockedConstruction<DataSet> dataSets = mockConstruction(DataSet.class,
            (dataSet, context) -> {
                doThrow(failure).when(dataSet).poll();
                doThrow(closeFailure).when(dataSet).close();
            })) {
            IOException thrown = assertThrows(IOException.class, () -> DataSet.main(new String[0]));
            assertSame(failure, thrown);
            assertSame(closeFailure, thrown.getSuppressed()[0]);
            verify(dataSets.constructed().getFirst()).close();
        }
    }

    @Test
    void resource_returnsDatasetChanges() {
        assertEquals(
            SubscriptionResourceType.datasetChanges,
            DataSet.getResourceType("RESOURCE", ORE, RESOURCE_MAP_LIST));
    }

    @Test
    void data_isIgnored() {
        assertThrows(
            IgnoredResourceTypeException.class,
            () -> DataSet.getResourceType("DATA", "text/csv", null));
        assertThrows(IgnoredResourceTypeException.class,
                     () -> DataSet.getResourceType("DATA", "text/csv", RESOURCE_MAP_LIST));
    }

    @Test
    void metadataPortal_returnsPortalMetaChanges() {
        assertEquals(SubscriptionResourceType.portalMetaChanges,
                     DataSet.getResourceType("METADATA", PORTAL_1_0_0, null));
        assertEquals(SubscriptionResourceType.portalMetaChanges,
                     DataSet.getResourceType("METADATA", PORTAL_1_1_0, null));
    }

    @Test
    void metadataPortalWithResourceMap_returnsPortalMetaChanges() {
        assertEquals(SubscriptionResourceType.portalMetaChanges, DataSet.getResourceType(
            "METADATA", PORTAL_1_0_0, RESOURCE_MAP_LIST));
        assertEquals(SubscriptionResourceType.portalMetaChanges, DataSet.getResourceType(
            "METADATA", PORTAL_1_1_0, RESOURCE_MAP_LIST));
    }

    @Test
    void metadataWithResourceMap_isIgnored() {
        assertThrows(
            IgnoredResourceTypeException.class,
            () -> DataSet.getResourceType("METADATA", ORE, RESOURCE_MAP_LIST));
    }

    @Test
    void metadataWithNullResourceMap_returnsDatasetChanges() {
        assertEquals(SubscriptionResourceType.datasetChanges,
                     DataSet.getResourceType("METADATA", ORE, null));
    }

    @Test
    void metadataWithMalformedResourceMap_returnsDatasetChanges() {
        assertEquals(SubscriptionResourceType.datasetChanges,
                     DataSet.getResourceType("METADATA", ORE, List.of()));
        assertEquals(SubscriptionResourceType.datasetChanges,
                     DataSet.getResourceType("METADATA", ORE, List.of(" ")));
    }

    @Test
    void unknownFormatType_isUnsupported() {
        assertThrows(
            UnsupportedResourceTypeException.class,
            () -> DataSet.getResourceType("BOGUS", ORE, null));
    }

    @Test
    void missingFormatType_isUnsupported() {
        assertThrows(IllegalArgumentException.class,
                     () -> DataSet.getResourceType(null, ORE, null));
    }

    @Test
    void missingFormatId_isUnsupported() {
        assertThrows(IllegalArgumentException.class,
                     () -> DataSet.getResourceType("METADATA", null, null));
    }

    @Test
    void poll_savesOnlyNewestModificationPerNode() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String node1 = "urn:node:ONE";
        String node2 = "urn:node:TWO";
        Instant newestForNode1 = Instant.parse("2026-01-02T00:00:00Z");
        Instant olderForNode1 = Instant.parse("2026-01-01T00:00:00Z");
        Instant onlyForNode2 = Instant.parse("2026-01-03T00:00:00Z");

        ObjectNode facets = mapper.createObjectNode();
        ArrayNode buckets = facets.putObject("facets").putObject("mns").putArray("buckets");
        buckets.addObject().put("val", node1);
        buckets.addObject().put("val", node2);

        ObjectNode pollResponse = mapper.createObjectNode();
        ArrayNode docs = pollResponse.putObject("response").putArray("docs");
        docs.add(datasetDoc(mapper, "pid-1", node1, newestForNode1));
        docs.add(datasetDoc(mapper, "pid-2", node1, olderForNode1));
        docs.add(datasetDoc(mapper, "pid-3", node2, onlyForNode2));
        pollResponse.put("nextCursorMark", "*");

        SolrQueryClient solrQueryClient = mock(SolrQueryClient.class);
        when(solrQueryClient.query(argThat(params ->
                                               params != null && "0".equals(params.get("rows")))))
            .thenReturn(facets);
        when(solrQueryClient.query(argThat(params ->
                                               params != null
                                                   && "obsoletedBy".equals(params.get("fl")))))
            .thenReturn(responseWithDocs(mapper));
        when(solrQueryClient.query(argThat(params ->
                                               params != null && params.containsKey("cursorMark"))))
            .thenReturn(pollResponse);

        try (MockedStatic<SubscriptionProcessor> subscriptionProcessorStatic =
                 mockStatic(SubscriptionProcessor.class);
             MockedStatic<HttpUtils> httpUtilsStatic = mockStatic(HttpUtils.class)) {
            subscriptionProcessorStatic.when(SubscriptionProcessor::getInstance)
                .thenReturn(mock(SubscriptionProcessor.class));
            httpUtilsStatic.when(() -> HttpUtils.doGet(
                "/lastModificationTime/datasetChanges", LastModificationTimes.class))
                .thenReturn(new LastModificationTimes(List.of(
                    new LastModificationTimes.Entry(0L, node1),
                    new LastModificationTimes.Entry(0L, node2))));
            httpUtilsStatic.when(() -> HttpUtils.doPut(any(), any())).thenReturn("");

            new DataSet(solrQueryClient).poll();

            httpUtilsStatic.verify(() -> HttpUtils.doPut(
                eq("/lastModificationTime/datasetChanges"),
                argThat(entries -> entries.size() == 2
                    && entries.contains(new LastModificationTimes.Entry(
                        newestForNode1.toEpochMilli(), node1))
                    && entries.contains(new LastModificationTimes.Entry(
                        onlyForNode2.toEpochMilli(), node2)))));
        }
    }

    private ObjectNode datasetDoc(
        ObjectMapper mapper, String pid, String nodeId, Instant dateModified) {
        ObjectNode doc = mapper.createObjectNode();
        doc.put("id", "old-" + pid);
        doc.put("obsoletedBy", pid);
        doc.put("authoritativeMN", nodeId);
        doc.put("dateModified", dateModified.toString());
        doc.put("formatId", ORE);
        doc.put("formatType", "RESOURCE");
        return doc;
    }

    private JsonNode responseWithDocs(ObjectMapper mapper) {
        ObjectNode response = mapper.createObjectNode();
        response.putObject("response").putArray("docs").add(mapper.createObjectNode());
        return response;
    }

    /**
     * Tests for getLatestVersion. They build DataSet with the test-only constructor and a
     * mocked SolrQueryClient. SubscriptionProcessor.getInstance() is mocked so the
     * constructor doesn't create a real processor.
     */
    @Nested
    class GetLatestVersion {
        private final ObjectMapper mapper = new ObjectMapper();
        private MockedStatic<SubscriptionProcessor> subscriptionProcessorStatic;
        private SolrQueryClient solrQueryClient;
        private DataSet dataSet;

        @BeforeEach
        void setUp() throws Exception {
            subscriptionProcessorStatic = mockStatic(SubscriptionProcessor.class);
            subscriptionProcessorStatic.when(SubscriptionProcessor::getInstance)
                .thenReturn(mock(SubscriptionProcessor.class));
            solrQueryClient = mock(SolrQueryClient.class);
            dataSet = new DataSet(solrQueryClient);
        }

        @AfterEach
        void tearDown() {
            subscriptionProcessorStatic.close();
        }

        @Test
        void returnsPidWhenItIsAlreadyLatest() throws Exception {
            String pid = "urn:uuid:bf44ce2b-d3c4-43ff-8108-b991552d5df4";
            stubLookup(pid, docWithoutObsoletedBy());

            assertEquals(pid, dataSet.getLatestVersion(pid));
            verify(solrQueryClient, times(1)).query(any());
        }

        @Test
        void followsChainToLatestVersion() throws Exception {
            String v1 = "urn:uuid:bf44ce2b-d3c4-43ff-8108-b991552d5df4";
            String v2 = "doi:10.5063/F14748CV";
            String v3 = "doi:10.5063/F1ABCDEF";
            stubLookup(v1, docWithObsoletedBy(v2));
            stubLookup(v2, docWithObsoletedBy(v3));
            stubLookup(v3, docWithoutObsoletedBy());

            assertEquals(v3, dataSet.getLatestVersion(v1));
            verify(solrQueryClient, times(3)).query(any());
        }

        @Test
        void startingFromMiddleOfChainReturnsLatest() throws Exception {
            String v2 = "doi:10.5063/F14748CV";
            String v3 = "doi:10.5063/F1ABCDEF";
            stubLookup(v2, docWithObsoletedBy(v3));
            stubLookup(v3, docWithoutObsoletedBy());

            assertEquals(v3, dataSet.getLatestVersion(v2));
        }

        @Test
        void returnsPidWhenPidIsNotFound() throws Exception {
            String pid = "urn:uuid:does-not-exist";
            stubLookup(pid, emptyResponse());

            assertEquals(pid, dataSet.getLatestVersion(pid));
        }

        @Test
        void stopsWhenNextVersionIsNotFound() throws Exception {
            String v1 = "urn:uuid:bf44ce2b-d3c4-43ff-8108-b991552d5df4";
            String v2 = "doi:10.5063/F14748CV";
            stubLookup(v1, docWithObsoletedBy(v2));
            stubLookup(v2, emptyResponse()); // e.g. v2 is private and filtered out

            assertEquals(v2, dataSet.getLatestVersion(v1));
        }

        @Test
        void treatsBlankObsoletedByAsLatest() throws Exception {
            String pid = "urn:uuid:bf44ce2b-d3c4-43ff-8108-b991552d5df4";
            stubLookup(pid, docWithObsoletedBy("  "));

            assertEquals(pid, dataSet.getLatestVersion(pid));
        }

        @Test
        void returnsNullForNullOrBlankPid() throws Exception {
            assertNull(dataSet.getLatestVersion(null));
            assertNull(dataSet.getLatestVersion(""));
            assertNull(dataSet.getLatestVersion("   "));
            verify(solrQueryClient, never()).query(any());
        }

        // ---------- helpers ----------

        /** Return the given response when Solr is queried for this id. */
        private void stubLookup(String id, JsonNode response) throws Exception {
            String expectedQ = "id:" + ClientUtils.escapeQueryChars(id);
            when(solrQueryClient.query(argThat(params ->
                                                   params != null
                                                       && expectedQ.equals(params.get("q"))
                                                       && "obsoletedBy".equals(params.get("fl"))
                                                       && "json".equals(params.get("wt")))))
                .thenReturn(response);
        }

        private JsonNode docWithObsoletedBy(String obsoletedBy) {
            ObjectNode doc = mapper.createObjectNode();
            doc.put("obsoletedBy", obsoletedBy);
            return responseWithDocs(doc);
        }

        private JsonNode docWithoutObsoletedBy() {
            // Solr leaves the field out when it has no value
            return responseWithDocs(mapper.createObjectNode());
        }

        private JsonNode emptyResponse() {
            return responseWithDocs();
        }

        private JsonNode responseWithDocs(ObjectNode... docs) {
            ObjectNode root = mapper.createObjectNode();
            ObjectNode response = root.putObject("response");
            response.put("numFound", docs.length);
            response.put("start", 0);
            ArrayNode docArray = response.putArray("docs");
            for (ObjectNode doc : docs) {
                docArray.add(doc);
            }
            return root;
        }
    }
}
