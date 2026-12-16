/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Date;
import java.util.Map;
import java.util.stream.Stream;
import org.geotools.api.data.Query;
import org.geotools.api.data.SimpleFeatureSource;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geotools.api.feature.type.AttributeDescriptor;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.CRS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Polygon;
import org.springframework.security.core.Authentication;

class BindingContractTest extends SnapshotTestSupport {
    private static final String ROUTE_QUERY = "?simplifyGeometries=original";

    @Test
    void registeredNativeDescriptorIsAvailableWithoutReadingPersonalData() throws Exception {
        Map<String, Object> parameters = parameters("SPATIAL_UNIT", false);
        parameters.remove("publicResource");
        SimpleFeatureType schema = datastore(parameters).getSchema("joined");

        AttributeDescriptor dateValue = schema.getDescriptor("DATE_2020_01_01");
        assertNotNull(schema.getDescriptor("ID"));
        assertNotNull(dateValue);
        assertEquals(Polygon.class, schema.getGeometryDescriptor().getType().getBinding());
        assertEquals(Double.class, dateValue.getType().getBinding());
        assertTrue(CRS.equalsIgnoreMetadata(schema.getCoordinateReferenceSystem(), CRS.decode("EPSG:25832", true)));
        assertEquals(0, reads());
    }

    @ParameterizedTest
    @CsvSource({
        "SPATIAL_UNIT, spatial-units/logical-id/allFeatures",
        "GEORESOURCE, georesources/logical-id/allFeatures",
        "INDICATOR, indicators/logical-id/space-id"
    })
    void undatedPublicReadsPreserveTheSnapshotContract(String type, String path) throws IOException {
        System.setProperty(TTL, "0");
        SimpleFeatureSource source = source(parameters(type, true));

        inRequest(null, () -> {
            ReferencedEnvelope bounds = source.getBounds();
            SimpleFeature record = firstFeature(source);
            assertEquals("native.record.7", record.getID());
            assertEquals("business-7", record.getAttribute("ID"));
            assertInstanceOf(Date.class, record.getAttribute("validStartDate"));
            assertNull(record.getAttribute("validEndDate"));
            assertNull(record.getAttribute("DATE_2020_01_01"));
            assertInstanceOf(Polygon.class, record.getDefaultGeometry());
            assertEquals(500000d, bounds.getMinX());
            return record;
        });
        assertEquals("/management/public/" + path + ROUTE_QUERY, lastRead().path());
        assertNull(lastRead().authorization());
        assertEquals(1, reads());

        reply(200, collection());
        assertEquals(0, inRequest(null, () -> source.getFeatures().size()).intValue());
        assertEquals(
                Double.class,
                source.getSchema().getDescriptor("DATE_2020_01_01").getType().getBinding());
        assertNull(lastRead().authorization());

        reply(200, GEOJSON.replace("business-7", "fresh-8"));
        assertEquals("fresh-8", inRequest(null, () -> firstFeature(source)).getAttribute("ID"));
        assertNull(lastRead().authorization());
        assertEquals(3, reads());
    }

    @ParameterizedTest
    @CsvSource({
        "SPATIAL_UNIT, spatial-units/logical-id",
        "GEORESOURCE, georesources/logical-id",
        "INDICATOR, indicators/logical-id/space-id"
    })
    void datedPublicReadsUseTheExistingDatedRoutes(String type, String path) throws IOException {
        Map<String, Object> parameters = parameters(type, true);
        parameters.put("readMode", "DATED");
        parameters.put("date", "2021-02-03");
        SimpleFeatureSource source = source(parameters);

        assertEquals(1, inRequest(null, () -> source.getFeatures().size()).intValue());
        assertEquals(
                "/management/public/" + path + "/2021/2/3" + ROUTE_QUERY,
                lastRead().path());
        assertNull(lastRead().authorization());
    }

    @ParameterizedTest
    @CsvSource({
        "SPATIAL_UNIT, spatial-units/logical-id/allFeatures, spatial-units/logical-id",
        "GEORESOURCE, georesources/logical-id/allFeatures, georesources/logical-id",
        "INDICATOR, indicators/logical-id/space-id, indicators/logical-id/space-id"
    })
    void personalBindingsForwardTheValidatedBearerForUndatedAndDatedReads(String type, String undated, String dated)
            throws IOException {
        Authentication identity = bearer("https://issuer.example.test", "reader", "reader-token");
        Map<String, Object> parameters = parameters(type, false);
        parameters.put("readMode", "UNDATED");
        SimpleFeatureSource source = source(parameters);
        assertEquals(1, inRequest(identity, () -> source.getCount(Query.ALL)).intValue());
        assertEquals("/management/" + undated + ROUTE_QUERY, lastRead().path());
        assertEquals("Bearer reader-token", lastRead().authorization());

        parameters.put("readMode", "DATED");
        parameters.put("date", "2021-02-03");
        SimpleFeatureSource historical = source(parameters);
        assertEquals(
                1, inRequest(identity, () -> historical.getCount(Query.ALL)).intValue());
        assertEquals(
                "/management/" + dated + "/2021/2/3" + ROUTE_QUERY, lastRead().path());
        assertEquals("Bearer reader-token", lastRead().authorization());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSnapshots")
    void snapshotDescriptorAndIdentityMismatchesFailClosed(String scenario, String body) throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", true));
        reply(200, body);

        assertThrows(IOException.class, () -> inRequest(null, () -> source.getCount(Query.ALL)), scenario);
        assertEquals(1, reads());
    }

    private static Stream<Arguments> invalidSnapshots() {
        return Stream.of(
                Arguments.of("unknown property", GEOJSON.replace("\"NAME\"", "\"notDeclared\"")),
                Arguments.of(
                        "numeric type mismatch",
                        GEOJSON.replace("\"DATE_2020_01_01\":null", "\"DATE_2020_01_01\":\"bad\"")),
                Arguments.of("geometry mismatch", GEOJSON.replace(POLYGON, "\"type\":\"Point\",\"coordinates\":[1,2]")),
                Arguments.of(
                        "declared CRS mismatch",
                        GEOJSON.replace(
                                "\"features\":",
                                "\"crs\":{\"type\":\"name\",\"properties\":{\"name\":\"EPSG:4326\"}},\"features\":")),
                Arguments.of("missing record ID", GEOJSON.replace("\"id\":\"native.record.7\",", "")),
                Arguments.of("null record ID", GEOJSON.replace("\"id\":\"native.record.7\"", "\"id\":null")),
                Arguments.of("duplicate record ID", collection(RECORD, RECORD)));
    }

    @ParameterizedTest
    @CsvSource({
        "nativeCrs, EPSG:4326",
        "nativeSpec, ID:String",
        "typeName, bad/name",
        "resourceId, bad/id",
        "spatialUnitId, bad/id",
        "resourceType, UNKNOWN",
        "baseUrl, ftp://example.test/management",
        "baseUrl, http://example.test/management?unexpected=query",
        "readMode, UNKNOWN",
        "readMode, DATED",
        "date, 2021-02-03"
    })
    void invalidPublicationBindingsAreRejectedBeforeAnyDataRead(String key, String value) {
        Map<String, Object> parameters = parameters("INDICATOR", true);
        parameters.put(key, value);

        assertThrows(IOException.class, () -> datastore(parameters));
        assertEquals(0, reads());
    }

    @Test
    void anInvalidCalendarDateIsRejectedBeforeAnyDataRead() {
        Map<String, Object> parameters = parameters("INDICATOR", true);
        parameters.put("readMode", "DATED");
        parameters.put("date", "2021-02-30");

        assertThrows(IOException.class, () -> datastore(parameters));
        assertEquals(0, reads());
    }

    @Test
    void anIndicatorBindingRequiresASpatialUnitBeforeAnyDataRead() {
        Map<String, Object> parameters = parameters("INDICATOR", true);
        parameters.remove("spatialUnitId");

        assertThrows(IOException.class, () -> datastore(parameters));
        assertEquals(0, reads());
    }

    @Test
    void personalReadWithoutAnOwsRequestHasNoBackgroundIdentityFallback() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", false));

        assertThrows(IOException.class, source::getBounds);
        assertEquals(0, reads());
    }

    @Test
    void personalOwsReadWithoutAuthenticationNeverContactsDataManagement() throws IOException {
        SimpleFeatureSource source = source(parameters("INDICATOR", false));

        assertThrows(IOException.class, () -> inRequest(null, source::getBounds));
        assertEquals(0, reads());
    }

    private static SimpleFeature firstFeature(SimpleFeatureSource source) throws IOException {
        try (SimpleFeatureIterator features = source.getFeatures().features()) {
            return features.next();
        }
    }
}
