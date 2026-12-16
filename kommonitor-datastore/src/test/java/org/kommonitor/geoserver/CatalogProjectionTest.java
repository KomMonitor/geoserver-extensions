/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.PublishedInfo;
import org.geoserver.ows.Dispatcher;
import org.geoserver.ows.Request;
import org.geotools.api.data.Query;
import org.geotools.api.data.SimpleFeatureSource;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CatalogProjectionTest {
    private final Catalog delegate = mock(Catalog.class);

    private final Catalog catalog =
            (Catalog) new CatalogProjection().postProcessAfterInitialization(delegate, "localWorkspaceCatalog");

    @ParameterizedTest
    @CsvSource({"WMS, 1.1.1", "WMS, 1.3.0", "WFS, 1.0.0", "WFS, 1.1.0", "WFS, 2.0.0"})
    void capabilitiesKeepsReadablePublicAndUnrelatedLayers(String service, String version) throws Exception {
        FeatureTypeInfo unavailable = failed("restricted", new IOException("unavailable"));
        FeatureTypeInfo readable = readable("readable", false, extent(1, 2));
        FeatureTypeInfo shared = readable("shared", true, extent(3, 4));
        FeatureTypeInfo external = feature("external", "other-store", false);
        when(delegate.getFeatureTypes()).thenReturn(List.of(unavailable, readable, shared, external));
        Request request = capabilities(service);
        request.setVersion(version);

        List<FeatureTypeInfo> visible = withRequest(request, catalog::getFeatureTypes);

        assertEquals(3, visible.size());
        assertEquals(extent(1, 2), visible.get(0).boundingBox());
        assertEquals(extent(3, 4), visible.get(1).boundingBox());
        assertSame(external, visible.get(2));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 500})
    void capabilitiesHidesAFeatureTypeWhenDataManagementReturnsAnError(int status) throws IOException {
        String reason = "Data Management read failed with status " + status;
        FeatureTypeInfo feature = failed("restricted", new SnapshotFactory.SnapshotReadException(reason));
        when(delegate.getFeatureType("restricted-id")).thenReturn(feature);

        assertNull(withRequest(capabilities("WFS"), () -> catalog.getFeatureType("restricted-id")));
    }

    @Test
    void capabilitiesHidesTimeoutsInvalidSnapshotsAndMissingPersonalContext() throws IOException {
        FeatureTypeInfo timeout = failed("timeout", new HttpTimeoutException("timed out"));
        FeatureTypeInfo invalid = failed("invalid", new SnapshotFactory.SnapshotReadException("Invalid DM snapshot"));
        FeatureTypeInfo anonymous =
                failed("personal", new SnapshotFactory.SnapshotReadException("No validated personal token context"));
        when(delegate.getFeatureTypes()).thenReturn(List.of(timeout, invalid, anonymous));

        assertTrue(withRequest(capabilities("WMS"), catalog::getFeatureTypes).isEmpty());
    }

    @Test
    void capabilitiesReturnsNullForAReadableEmptyLayer() throws IOException {
        FeatureTypeInfo empty = readable("empty", false, new ReferencedEnvelope(DefaultGeographicCRS.WGS84));
        when(delegate.getFeatureType("empty-id")).thenReturn(empty);

        assertNull(withRequest(capabilities("WFS"), () -> catalog.getFeatureType("empty-id")));
    }

    @Test
    void groupWithoutVisibleChildrenIsOmitted() throws IOException {
        LayerInfo hidden = layer(failed("hidden", new IOException("unavailable")), "hidden");
        LayerGroupInfo group = group("empty", List.of(hidden));
        when(delegate.getLayerGroup("empty-id")).thenReturn(group);

        assertNull(withRequest(capabilities("WMS"), () -> catalog.getLayerGroup("empty-id")));
    }

    @Test
    void groupBoundsAndChildrenUseOnlyVisibleLayersFromTheSecuredCatalog() throws IOException {
        FeatureTypeInfo privateFeature = failed("unreadable", new IOException("unavailable"));
        LayerInfo hidden = layer(privateFeature, "unreadable");
        LayerInfo visible = layer(readable("readable", false, extent(1, 4)), "readable");
        LayerInfo shared = layer(readable("shared", true, extent(3, 9)), "shared");
        LayerInfo outsideSecuredCatalog = mock(LayerInfo.class);
        when(outsideSecuredCatalog.getId()).thenReturn("not-visible-id");
        LayerGroupInfo group = group("combined", List.of(hidden, visible, shared, outsideSecuredCatalog));
        when(delegate.getLayerGroup("combined-id")).thenReturn(group);

        LayerGroupInfo projected = withRequest(capabilities("WMS"), () -> catalog.getLayerGroup("combined-id"));

        assertEquals(2, projected.getLayers().size());
        assertEquals(extent(1, 9), projected.getBounds());
        assertEquals(extent(-100, 100), group.getBounds());
        assertEquals(4, group.getLayers().size());
    }

    @ParameterizedTest
    @CsvSource({"WMS, GetMap", "WFS, GetFeature", "WCS, GetCapabilities"})
    void otherRequestsReceiveTheSecuredCatalogEntryWithoutProjection(String service, String operation)
            throws IOException {
        FeatureTypeInfo feature = feature("restricted", SnapshotFactory.DATASTORE_TYPE, false);
        SimpleFeatureSource source = mock(SimpleFeatureSource.class);
        doReturn(source).when(feature).getFeatureSource(null, null);
        when(delegate.getFeatureType("restricted-id")).thenReturn(feature);

        Request request = OwsTestRequests.request(service, operation);
        assertSame(feature, withRequest(request, () -> catalog.getFeatureType("restricted-id")));
        verifyNoInteractions(source);
    }

    @Test
    void logsTheQualifiedLayerNameAndReasonWithoutRawExceptionContent() throws IOException {
        FeatureTypeInfo denied = failed(
                "restricted",
                new SnapshotFactory.SnapshotReadException(
                        "Data Management read failed with status 403", new IOException("sensitive exception detail")));
        FeatureTypeInfo invalid = failed("invalid", new IOException("sensitive exception detail"));
        when(delegate.getFeatureTypes()).thenReturn(List.of(denied, invalid));
        List<String> messages = new ArrayList<>();
        Logger logger = (Logger) LogManager.getLogger(CatalogProjection.class);
        Level original = logger.getLevel();
        AbstractAppender appender = new AbstractAppender("projection-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            assertTrue(
                    withRequest(capabilities("WMS"), catalog::getFeatureTypes).isEmpty());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(original);
            appender.stop();
        }

        assertTrue(
                messages.stream().anyMatch(message -> message.contains("maps:restricted") && message.contains("403")));
        assertTrue(messages.stream()
                .anyMatch(message -> message.contains("maps:invalid") && message.contains("IOException")));
        assertFalse(messages.stream().anyMatch(message -> message.contains("sensitive exception detail")));
    }

    private static Request capabilities(String service) {
        return OwsTestRequests.request(service, "GetCapabilities");
    }

    private static <T> T withRequest(Request request, Supplier<T> read) {
        Dispatcher.REQUEST.set(request);
        try {
            return read.get();
        } finally {
            Dispatcher.REQUEST.remove();
        }
    }

    private static FeatureTypeInfo feature(String name, String datastoreType, boolean publicResource) {
        DataStoreInfo store = mock(DataStoreInfo.class);
        when(store.getConnectionParameters())
                .thenReturn(Map.of("dbtype", datastoreType, "publicResource", publicResource));
        FeatureTypeInfo feature = mock(FeatureTypeInfo.class);
        when(feature.getStore()).thenReturn(store);
        when(feature.getId()).thenReturn(name + "-id");
        when(feature.prefixedName()).thenReturn("maps:" + name);
        return feature;
    }

    private static FeatureTypeInfo readable(String name, boolean publicResource, ReferencedEnvelope bounds)
            throws IOException {
        FeatureTypeInfo feature = feature(name, SnapshotFactory.DATASTORE_TYPE, publicResource);
        SimpleFeatureSource source = mock(SimpleFeatureSource.class);
        when(source.getBounds(Query.ALL)).thenReturn(bounds);
        when(feature.getNativeCRS()).thenReturn(DefaultGeographicCRS.WGS84);
        doReturn(source).when(feature).getFeatureSource(null, null);
        return feature;
    }

    private static FeatureTypeInfo failed(String name, IOException failure) throws IOException {
        FeatureTypeInfo feature = feature(name, SnapshotFactory.DATASTORE_TYPE, false);
        SimpleFeatureSource source = mock(SimpleFeatureSource.class);
        when(source.getBounds(Query.ALL)).thenThrow(failure);
        doReturn(source).when(feature).getFeatureSource(null, null);
        return feature;
    }

    private LayerInfo layer(FeatureTypeInfo feature, String name) {
        LayerInfo layer = mock(LayerInfo.class);
        when(layer.getResource()).thenReturn(feature);
        when(layer.getId()).thenReturn(name + "-id");
        when(layer.prefixedName()).thenReturn("maps:" + name);
        when(layer.isEnabled()).thenReturn(true);
        when(layer.isAdvertised()).thenReturn(true);
        when(delegate.getLayer(name + "-id")).thenReturn(layer);
        return layer;
    }

    private static LayerGroupInfo group(String name, List<PublishedInfo> layers) {
        LayerGroupInfo group = mock(LayerGroupInfo.class);
        when(group.getId()).thenReturn(name + "-id");
        when(group.getLayers()).thenReturn(layers);
        when(group.getBounds()).thenReturn(extent(-100, 100));
        return group;
    }

    private static ReferencedEnvelope extent(double minimum, double maximum) {
        return new ReferencedEnvelope(minimum, maximum, minimum, maximum, DefaultGeographicCRS.WGS84);
    }
}
