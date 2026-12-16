/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.PublishedInfo;
import org.geoserver.ows.Request;
import org.geoserver.ows.Response;
import org.geoserver.ows.SOAPAwareResponse;
import org.geoserver.platform.Service;
import org.geoserver.platform.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

class PrivateResponseTest {
    private final Catalog catalog = mock(Catalog.class);

    private final PrivateResponse callback = new PrivateResponse(catalog);

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @CsvSource({
        "LAYERS, maps:restricted",
        "layers, restricted",
        "QUERY_LAYERS, restricted",
        "LAYER, restricted",
        "TYPENAME, maps:restricted",
        "TYPENAMES, restricted",
        "TYPENAMES, '(maps:public)(maps:restricted,foreign:districts)'",
        "TYPENAMES, otherPrefix:restricted"
    })
    void namedPrivateLayersReceivePrivateHeaders(String key, String names) {
        setFeatures(privateFeature());
        Request request = kvp("WFS", "GetFeature", key, names);
        callback.init(request);

        assertPrivate(request);
    }

    @Test
    void aPrivateQueryLayerAppliesEvenWhenTheDisplayedLayerIsPublic() {
        setFeatures(privateFeature());
        Request request = kvp("WMS", "GetFeatureInfo", "layers", "maps:public");
        request.setRawKvp(Map.of("LAYERS", "maps:public", "query_layers", List.of("maps:public", "maps:restricted")));
        callback.init(request);

        assertPrivate(request);
    }

    @Test
    void aNamedGroupWithANestedPrivateLayerGetsThePrivatePolicy() {
        LayerInfo child = mock(LayerInfo.class);
        FeatureTypeInfo feature = privateFeature();
        when(child.getResource()).thenReturn(feature);
        LayerGroupInfo inner = group("inner", List.of(child));
        LayerGroupInfo outer = group("outer", List.of(inner));
        when(catalog.getLayerGroups()).thenReturn(List.of(outer, inner));
        Request request = kvp("WMS", "GetMap", "LAYERS", "outer");
        callback.init(request);

        assertPrivate(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"maps:public", "maps:foreign"})
    void publicAndUnrelatedLayersKeepDefaultHeadersForAuthenticatedUsers(String name) {
        authenticate();
        setFeatures(
                privateFeature(),
                feature("public", SnapshotFactory.DATASTORE_TYPE, true),
                feature("foreign", "unrelated-store", false));
        Request request = kvp("WMS", "GetMap", "LAYERS", name);
        callback.init(request);

        assertDefault(request);
    }

    @Test
    void anonymousCapabilitiesKeepsDefaultHeadersEvenAfterAPrivateSnapshotAttempt() {
        SecurityContextHolder.getContext()
                .setAuthentication(new AnonymousAuthenticationToken(
                        "test-key", "anonymous", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        setFeatures(privateFeature());
        Request request = kvp("WMS", "GetCapabilities", "LAYERS", "restricted");
        callback.init(request);
        assertDefault(request);

        request.getHttpRequest().setAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE, Boolean.TRUE);
        Response delegate = delegate();
        String[][] original = {{"Cache-Control", "public"}};
        when(delegate.getHeaders(null, null)).thenReturn(original);
        assertSame(
                original,
                callback.responseDispatched(request, null, null, delegate).getHeaders(null, null));
    }

    @Test
    void authenticatedCapabilitiesIsPrivateWhenTheCatalogContainsPrivateLayers() {
        authenticate();
        setFeatures(privateFeature());
        Request request = kvp("WMS", "GetCapabilities", "VERSION", "1.3.0");
        callback.init(request);

        assertPrivate(request);
    }

    @Test
    void authenticatedCapabilitiesKeepsDefaultHeadersForAPublicCatalog() {
        authenticate();
        setFeatures(feature("public", SnapshotFactory.DATASTORE_TYPE, "TrUe"));
        Request request = kvp("WMS", "GetCapabilities", "VERSION", "1.3.0");
        callback.init(request);

        assertDefault(request);
    }

    @Test
    void namelessXmlPostIsPrivateAndTheBodyRemainsAvailableForDispatch() throws Exception {
        setFeatures(privateFeature());
        Request request = xml("<wfs:GetFeature xmlns:wfs='http://www.opengis.net/wfs/2.0'/>");
        callback.init(request);

        assertPrivate(request);
        assertTrue(request.getInput().readLine().startsWith("<wfs:GetFeature "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/xml", "application/soap+xml", "multipart/form-data; boundary=example"})
    void namelessPostsNeverReadOrRemarkTheDispatcherInput(String contentType) {
        setFeatures(privateFeature());
        Request request = OwsTestRequests.request(null, null);
        request.setHttpResponse(mock(HttpServletResponse.class));
        when(request.getHttpRequest().getContentType()).thenReturn(contentType);
        BufferedReader reader = spy(new BufferedReader(new StringReader("<GetFeature service='WFS'/>")));
        request.setInput(reader);
        callback.init(request);

        assertPrivate(request);
        assertSame(reader, request.getInput());
        verifyNoInteractions(reader);
    }

    @Test
    void aNamelessPostKeepsDefaultHeadersWhenAllLayersArePublic() {
        setFeatures(feature("public", SnapshotFactory.DATASTORE_TYPE, true));
        Request request = xml("<GetFeature service='WFS'/>");
        callback.init(request);

        assertDefault(request);
    }

    @ParameterizedTest
    @CsvSource({"WFS, GetCapabilities", "WCS, GetCoverage"})
    void dispatchRestoresDefaultHeadersWhenAnInitiallyUnresolvedRequestIsOutsideThePolicy(
            String serviceName, String operation) {
        setFeatures(privateFeature());
        Request request = xml(" ".repeat(65536) + "<" + operation + " service='" + serviceName + "'/>");
        HttpServletResponse response = request.getHttpResponse();
        when(response.getHeaders("Cache-Control")).thenReturn(List.of("public", "max-age=60"));
        when(response.getHeaders("Expires")).thenReturn(List.of("later"));
        callback.init(request);
        assertPrivate(request);

        Service service = mock(Service.class);
        when(service.getId()).thenReturn(serviceName);
        request.setService(serviceName);
        request.setRequest(operation);
        callback.serviceDispatched(request, service);

        assertFalse(isMarkedPrivate(request));
        verify(response).setHeader("Cache-Control", "public");
        verify(response).addHeader("Cache-Control", "max-age=60");
        verify(response).setHeader("Expires", "later");
    }

    @Test
    void anExplicitlyDifferentOwsServiceKeepsDefaultHeadersEvenWithALayerParameter() {
        Request request = kvp("WCS", "GetCoverage", "LAYERS", "restricted");
        callback.init(request);
        assertDefault(request);

        Request xml = xml("<GetCoverage service='WCS'/>");
        xml.setPath("wcs");
        callback.init(xml);
        assertDefault(xml);
        verifyNoInteractions(catalog);
    }

    @Test
    void initSetsHeadersBeforeAnErrorCanBypassResponseDispatch() {
        setFeatures(privateFeature());
        Request request = OwsTestRequests.request(null, null);
        request.setRawKvp(Map.of("SeRvIcE", "WFS", "request", "GetFeature", "TYPENAMES", "(maps:restricted)"));
        request.setHttpResponse(mock(HttpServletResponse.class));
        callback.init(request);
        request.setError(new ServiceException("Layer could not be read"));

        assertPrivate(request);
    }

    @Test
    void responseHeadersReplaceBothCacheHeadersWhenASnapshotMarksTheRequestLate() {
        Request request = kvp("WMS", "GetMap", "LAYERS", "public");
        callback.init(request);
        assertNull(request.getHttpRequest().getAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE));
        Response delegate = delegate();
        when(delegate.getHeaders(null, null)).thenReturn(new String[][] {
            {"cache-control", "public, max-age=60"}, {"eXpIrEs", "later"}, {"X-Other", "retained"}
        });
        Response wrapped = callback.responseDispatched(request, null, null, delegate);
        request.getHttpRequest().setAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE, Boolean.TRUE);

        assertArrayEquals(
                new String[][] {{"X-Other", "retained"}, {"Cache-Control", "private, no-store"}},
                wrapped.getHeaders(null, null));
        verify(request.getHttpResponse()).setHeader("Cache-Control", null);
        verify(request.getHttpResponse()).setHeader("Expires", null);
    }

    @Test
    void soapResponsesRetainTheDelegateBodyType() {
        Request request = kvp("WFS", "GetFeature", "TYPENAMES", "maps:restricted");
        Response delegate = mock(Response.class, withSettings().extraInterfaces(SOAPAwareResponse.class));
        doReturn(Object.class).when(delegate).getBinding();
        when(((SOAPAwareResponse) delegate).getBodyType()).thenReturn("FeatureCollection");

        Response wrapped = callback.responseDispatched(request, null, null, delegate);

        SOAPAwareResponse soap = assertInstanceOf(SOAPAwareResponse.class, wrapped);
        assertEquals("FeatureCollection", soap.getBodyType());
    }

    private static Request kvp(String service, String operation, String key, Object value) {
        Request request = OwsTestRequests.request(service, operation);
        request.setRawKvp(Map.of(key, value));
        request.setHttpResponse(mock(HttpServletResponse.class));
        return request;
    }

    private static Request xml(String body) {
        Request request = OwsTestRequests.request(null, null);
        request.setHttpResponse(mock(HttpServletResponse.class));
        request.setInput(new BufferedReader(new StringReader(body)));
        return request;
    }

    private static void assertPrivate(Request request) {
        assertTrue(isMarkedPrivate(request));
        verify(request.getHttpResponse()).setHeader("Cache-Control", "private, no-store");
        verify(request.getHttpResponse()).setHeader("Expires", null);
    }

    private static void assertDefault(Request request) {
        assertFalse(isMarkedPrivate(request));
        verifyNoInteractions(request.getHttpResponse());
    }

    private static boolean isMarkedPrivate(Request request) {
        return Boolean.TRUE.equals(request.getHttpRequest().getAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE));
    }

    private void setFeatures(FeatureTypeInfo... features) {
        when(catalog.getFeatureTypes()).thenReturn(List.of(features));
    }

    private static FeatureTypeInfo privateFeature() {
        return feature("restricted", SnapshotFactory.DATASTORE_TYPE, null);
    }

    private static FeatureTypeInfo feature(String name, String datastoreType, Object publicResource) {
        FeatureTypeInfo feature = mock(FeatureTypeInfo.class);
        DataStoreInfo store = mock(DataStoreInfo.class);
        doReturn(
                        publicResource == null
                                ? Map.of("dbtype", datastoreType)
                                : Map.of("dbtype", datastoreType, "publicResource", publicResource))
                .when(store)
                .getConnectionParameters();
        when(feature.getStore()).thenReturn(store);
        when(feature.getName()).thenReturn(name);
        when(feature.prefixedName()).thenReturn("maps:" + name);
        return feature;
    }

    private static LayerGroupInfo group(String name, List<PublishedInfo> layers) {
        LayerGroupInfo group = mock(LayerGroupInfo.class);
        when(group.getId()).thenReturn(name + "-id");
        when(group.getName()).thenReturn(name);
        when(group.prefixedName()).thenReturn("maps:" + name);
        when(group.getLayers()).thenReturn(layers);
        return group;
    }

    private static Response delegate() {
        Response response = mock(Response.class);
        doReturn(Object.class).when(response).getBinding();
        return response;
    }

    private static void authenticate() {
        SecurityContextHolder.getContext()
                .setAuthentication(UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of()));
    }
}
