/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import org.geotools.api.data.Query;
import org.geotools.api.data.SimpleFeatureSource;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Polygon;
import org.springframework.security.core.Authentication;

class SnapshotCacheTest extends SnapshotTestSupport {
    private static final String ISSUER = "https://issuer.example.test";

    @Test
    void theSameIdentityReusesASnapshotAcrossRequestsWithinTheTtl() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", false));
        Authentication first = bearer(ISSUER, "reader", "first-token");
        Authentication renewed = bearer(ISSUER, "reader", "renewed-token");

        assertEquals(1, count(source, first));
        assertEquals(1, count(source, renewed));
        assertEquals(1, reads());
    }

    @Test
    void readerChangesToPropertiesGeometryAndDatesLeaveCachedFeaturesIntact() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", true));
        SimpleFeature first = inRequest(null, () -> firstFeature(source));
        Date start = (Date) first.getAttribute("validStartDate");
        long originalTime = start.getTime();
        first.setAttribute("NAME", "changed");
        start.setTime(0);
        Polygon polygon = (Polygon) first.getDefaultGeometry();
        polygon.getExteriorRing().getCoordinateSequence().setOrdinate(0, 0, 42);

        SimpleFeature second = inRequest(null, () -> firstFeature(source));
        assertEquals(first.getID(), second.getID());
        assertEquals("District", second.getAttribute("NAME"));
        assertEquals(originalTime, ((Date) second.getAttribute("validStartDate")).getTime());
        Polygon original = (Polygon) second.getDefaultGeometry();
        assertEquals(500000, original.getExteriorRing().getCoordinateSequence().getX(0));
        assertEquals(1, reads());
    }

    private static SimpleFeature firstFeature(SimpleFeatureSource source) throws IOException {
        try (SimpleFeatureIterator features = source.getFeatures().features()) {
            return features.next();
        }
    }

    @Test
    void aDifferentIdentityReadsDataManagementAgainEvenWithTheSamePrincipalNameAtAnotherIssuer() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", false));
        assertEquals(1, count(source, bearer(ISSUER, "reader", "first-token")));
        assertEquals(1, count(source, bearer(ISSUER, "other-reader", "other-token")));
        assertEquals(1, count(source, bearer("https://other.example.test", "reader", "other-issuer-token")));

        assertEquals(3, reads());
        assertEquals("Bearer other-issuer-token", lastRead().authorization());
    }

    @Test
    void publicSnapshotsAreSharedWithoutForwardingAnIdentity() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", true));
        assertEquals(1, count(source, bearer(ISSUER, "reader", "unused-token")));
        assertNull(lastRead().authorization());
        assertEquals(1, count(source, null));

        assertEquals(1, reads());
    }

    @Test
    void aChangedDescriptorCannotReuseAnOlderSnapshotOfTheSameResource() throws IOException {
        Map<String, Object> parameters = parameters("INDICATOR", true);
        assertEquals(1, count(source(parameters), null));
        parameters.put("nativeSpec", NATIVE_SPEC.replace("NAME:String,", ""));
        SimpleFeatureSource changed = source(parameters);

        assertThrows(IOException.class, () -> count(changed, null));
        assertEquals(2, reads());
    }

    @Test
    void upstreamErrorsAndInvalidSnapshotsAreRetriedAndOnlySuccessfulReadsAreCached() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", true));
        reply(500, "failure");
        assertThrows(IOException.class, () -> count(source, null));
        reply(200, "{\"type\":\"invalid\"}");
        assertThrows(IOException.class, () -> count(source, null));
        reply(200, GEOJSON);

        assertEquals(1, count(source, null));
        assertEquals(1, count(source, null));
        assertEquals(3, reads());
    }

    @Test
    void firstRequestAfterExpiryObservesRevokedReadPermission() throws Exception {
        System.setProperty(TTL, "1");
        SimpleFeatureSource source = source(parameters("INDICATOR", false));
        Authentication reader = bearer(ISSUER, "reader", "reader-token");
        assertEquals(1, count(source, reader));
        reply(403, "forbidden");

        Thread.sleep(Duration.ofSeconds(1).toMillis());
        IOException denied = assertThrows(IOException.class, () -> count(source, reader));
        assertEquals("Data Management read failed with status 403", denied.getMessage());
        assertEquals(2, reads());
    }

    @Test
    void zeroTtlDisablesSharedCachingWhileKeepingOneSnapshotPerRequest() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", true));
        System.setProperty(TTL, "0");

        inRequest(null, () -> {
            assertEquals(1, source.getCount(Query.ALL));
            assertEquals(1, source.getFeatures().size());
            return null;
        });
        assertEquals(1, reads());

        assertEquals(1, count(source, null));
        assertEquals(2, reads());
    }

    @Test
    void configurableTtlHasADefaultOfFifteenSecondsAndAnUpperLimitOfThirtySeconds() {
        assertEquals(Duration.ofSeconds(15).toNanos(), SnapshotFactory.cacheTtlNanos());
        System.setProperty(TTL, "7");
        assertEquals(Duration.ofSeconds(7).toNanos(), SnapshotFactory.cacheTtlNanos());
        System.setProperty(TTL, "120");
        assertEquals(Duration.ofSeconds(30).toNanos(), SnapshotFactory.cacheTtlNanos());
    }

    @Test
    void entryLimitEvictsTheLeastRecentlyUsedSnapshot() throws IOException {
        System.setProperty(MAX_ENTRIES, "2");
        SimpleFeatureSource source = source(parameters("INDICATOR", false));
        Authentication first = bearer(ISSUER, "first", "first-token");
        Authentication second = bearer(ISSUER, "second", "second-token");
        Authentication third = bearer(ISSUER, "third", "third-token");

        assertEquals(1, count(source, first));
        assertEquals(1, count(source, second));
        assertEquals(1, count(source, first));
        assertEquals(1, count(source, third));
        assertEquals(1, count(source, first));
        assertEquals(3, reads());
        assertEquals(1, count(source, second));
        assertEquals(4, reads());
    }

    @Test
    void featureLimitLeavesLargeSnapshotsOutOfTheSharedCache() throws IOException {
        System.setProperty(MAX_FEATURES, "1");
        SimpleFeatureSource source = source(parameters("INDICATOR", true));
        reply(200, collection(RECORD, feature("native.record.8", "business-8")));

        assertEquals(2, count(source, null));
        assertEquals(2, count(source, null));
        assertEquals(2, reads());
        reply(200, GEOJSON);
        assertEquals(1, count(source, null));
        assertEquals(1, count(source, null));
        assertEquals(3, reads());
    }

    private static int count(SimpleFeatureSource source, Authentication identity) throws IOException {
        return inRequest(identity, () -> source.getCount(Query.ALL));
    }
}
