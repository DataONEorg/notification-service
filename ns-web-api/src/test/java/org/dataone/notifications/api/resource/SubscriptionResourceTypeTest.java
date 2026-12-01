package org.dataone.notifications.api.resource;

import org.dataone.notifications.resource.SubscriptionResourceType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SubscriptionResourceTypeTest {

    @Test
    void fromString() {
        assertEquals(
            SubscriptionResourceType.datasetChanges,
            SubscriptionResourceType.fromString("datasetChanges"));
        assertEquals(
            SubscriptionResourceType.datasetChanges,
            SubscriptionResourceType.fromString("dataset-changes"));
        assertEquals(
            SubscriptionResourceType.datasetChanges,
            SubscriptionResourceType.fromString("DATASETCHANGES"));

        assertEquals(
            SubscriptionResourceType.testType,
            SubscriptionResourceType.fromString("testType"));
        assertEquals(
            SubscriptionResourceType.testType,
            SubscriptionResourceType.fromString("test-type"));
        assertEquals(
            SubscriptionResourceType.testType,
            SubscriptionResourceType.fromString("TESTTYPE"));
        assertEquals(
            SubscriptionResourceType.testType,
            SubscriptionResourceType.fromString("TEST-TYPE"));

        assertEquals(
            SubscriptionResourceType.testNoType,
            SubscriptionResourceType.fromString("testNoType"));
        assertEquals(
            SubscriptionResourceType.testNoType,
            SubscriptionResourceType.fromString("test-no-type"));
        assertEquals(
            SubscriptionResourceType.testNoType,
            SubscriptionResourceType.fromString("testNOTYPE"));

        assertThrows(
            IllegalArgumentException.class,
            () -> SubscriptionResourceType.fromString("not-a-real-resource"));
    }
}
