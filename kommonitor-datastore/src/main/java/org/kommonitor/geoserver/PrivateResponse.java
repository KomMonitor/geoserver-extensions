/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.PublishedInfo;
import org.geoserver.ows.AbstractDispatcherCallback;
import org.geoserver.ows.Request;
import org.geoserver.ows.Response;
import org.geoserver.ows.SOAPAwareResponse;
import org.geoserver.platform.Operation;
import org.geoserver.platform.Service;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.context.SecurityContextHolder;

/** Applies an identity-specific cache policy to WMS and WFS responses. */
public final class PrivateResponse extends AbstractDispatcherCallback {
    private static final String CACHE_CONTROL = "Cache-Control";

    private static final String CACHE_POLICY = "private, no-store";

    private static final String EXPIRES = "Expires";

    private static final String ORIGINAL_CACHE_HEADERS = PrivateResponse.class.getName() + ".originalCacheHeaders";

    private static final Set<String> LAYER_PARAMETERS =
            Set.of("LAYERS", "QUERY_LAYERS", "LAYER", "TYPENAME", "TYPENAMES");

    private static final AuthenticationTrustResolver TRUST = new AuthenticationTrustResolverImpl();

    private final Catalog catalog;

    public PrivateResponse(Catalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public Request init(Request request) {
        HttpServletRequest http = request.getHttpRequest();
        if (http != null && shouldBePrivate(request)) {
            http.setAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE, Boolean.TRUE);
            HttpServletResponse response = request.getHttpResponse();
            if (response != null) {
                http.setAttribute(
                        ORIGINAL_CACHE_HEADERS,
                        new CacheHeaders(
                                List.copyOf(response.getHeaders(CACHE_CONTROL)),
                                List.copyOf(response.getHeaders(EXPIRES))));
                response.setHeader(CACHE_CONTROL, CACHE_POLICY);
                response.setHeader(EXPIRES, null);
            }
        }
        return request;
    }

    @Override
    public Service serviceDispatched(Request request, Service service) {
        // The early policy is provisional when the request metadata did not identify a service or operation.
        if (!isMapOrFeatureService(service.getId()) || isAnonymousCapabilities(request)) {
            HttpServletRequest http = request.getHttpRequest();
            if (http != null) {
                if (http.getAttribute(ORIGINAL_CACHE_HEADERS) instanceof CacheHeaders original) {
                    original.restore(request.getHttpResponse());
                    http.removeAttribute(ORIGINAL_CACHE_HEADERS);
                }
                http.removeAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE);
            }
        }
        return service;
    }

    private record CacheHeaders(List<String> cacheControl, List<String> expires) {
        void restore(HttpServletResponse response) {
            restore(response, CACHE_CONTROL, cacheControl);
            restore(response, EXPIRES, expires);
        }

        private static void restore(HttpServletResponse response, String name, List<String> values) {
            response.setHeader(name, values.isEmpty() ? null : values.get(0));
            for (int i = 1; i < values.size(); i++) {
                response.addHeader(name, values.get(i));
            }
        }
    }

    private boolean shouldBePrivate(Request request) {
        String service = request.getService();
        String operation = request.getRequest();
        Map<String, Object> parameters = request.getRawKvp();
        if (parameters != null) {
            if (service == null) {
                service = parameter(parameters, "SERVICE");
            }
            if (operation == null) {
                operation = parameter(parameters, "REQUEST");
            }
        }
        if (!isCandidateService(service, request.getPath())) {
            return false;
        }
        if (isCapabilities(operation)) {
            return isAuthenticated() && hasPrivateFeature();
        }
        Set<String> names = layerNames(parameters);
        // Requests without usable names are private until GeoServer resolves their service and operation.
        if (names.isEmpty()) {
            return hasPrivateFeature();
        }
        return namesPrivateLayer(names);
    }

    private boolean namesPrivateLayer(Set<String> names) {
        for (FeatureTypeInfo feature : catalog.getFeatureTypes()) {
            if (isPrivateFeature(feature) && matches(names, feature.prefixedName(), feature.getName())) {
                return true;
            }
        }
        Set<String> visited = new HashSet<>();
        for (LayerGroupInfo group : catalog.getLayerGroups()) {
            if (matches(names, group.prefixedName(), group.getName()) && hasPrivateChild(group, visited)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPrivateFeature() {
        return catalog.getFeatureTypes().stream().anyMatch(PrivateResponse::isPrivateFeature);
    }

    private static boolean isPrivateFeature(FeatureTypeInfo feature) {
        if (!CatalogProjection.isKommonitor(feature)) {
            return false;
        }
        Object publicResource = feature.getStore().getConnectionParameters().get("publicResource");
        return !Boolean.parseBoolean(String.valueOf(publicResource));
    }

    private static boolean hasPrivateChild(LayerGroupInfo group, Set<String> visited) {
        if (!visited.add(group.getId())) {
            return false;
        }
        for (PublishedInfo child : group.getLayers()) {
            if (child instanceof LayerInfo layer
                    && layer.getResource() instanceof FeatureTypeInfo feature
                    && isPrivateFeature(feature)) {
                return true;
            }
            if (child instanceof LayerGroupInfo nested && hasPrivateChild(nested, visited)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(Set<String> names, String prefixedName, String name) {
        return names.contains(prefixedName) || names.contains(localName(name));
    }

    private static Set<String> layerNames(Map<String, Object> parameters) {
        Set<String> names = new HashSet<>();
        if (parameters != null) {
            parameters.forEach((key, value) -> {
                if (LAYER_PARAMETERS.contains(key.toUpperCase(Locale.ROOT))) {
                    for (String list : values(value)) {
                        for (String item : list.split("[,()]+")) {
                            String name = item.strip();
                            if (!localName(name).isBlank()) {
                                names.add(name);
                                names.add(localName(name));
                            }
                        }
                    }
                }
            });
        }
        return names;
    }

    private static String localName(String name) {
        return name == null ? "" : name.substring(name.lastIndexOf(':') + 1);
    }

    private static String parameter(Map<String, Object> parameters, String name) {
        for (Map.Entry<String, Object> entry : parameters.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey())) {
                List<String> candidates = values(entry.getValue());
                return candidates.isEmpty() ? null : candidates.get(0);
            }
        }
        return null;
    }

    private static List<String> values(Object value) {
        if (value instanceof String text) {
            return List.of(text);
        }
        if (value instanceof String[] array) {
            return List.of(array);
        }
        if (value instanceof List<?> list) {
            return list.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .toList();
        }
        return List.of();
    }

    private static boolean isCapabilities(String operation) {
        return "GetCapabilities".equalsIgnoreCase(operation);
    }

    private static boolean isAuthenticated() {
        return TRUST.isAuthenticated(SecurityContextHolder.getContext().getAuthentication());
    }

    private static boolean isMapOrFeatureService(String service) {
        return "WMS".equalsIgnoreCase(service) || "WFS".equalsIgnoreCase(service);
    }

    private static boolean isCandidateService(String service, String path) {
        return service == null
                ? isMapOrFeatureService(path) || "ows".equalsIgnoreCase(path)
                : isMapOrFeatureService(service);
    }

    private static boolean isAnonymousCapabilities(Request request) {
        return isCapabilities(request.getRequest()) && !isAuthenticated();
    }

    @Override
    public Response responseDispatched(Request request, Operation operation, Object value, Response delegate) {
        if (!isMapOrFeatureService(request.getService())) {
            return delegate;
        }
        if (delegate instanceof SOAPAwareResponse soap) {
            return new SoapCachePolicyResponse(request, delegate, soap);
        }
        return new CachePolicyResponse(request, delegate);
    }

    private static class CachePolicyResponse extends Response {
        private final Request request;

        private final Response delegate;

        CachePolicyResponse(Request request, Response delegate) {
            super(delegate.getBinding(), delegate.getOutputFormats());
            this.request = request;
            this.delegate = delegate;
        }

        @Override
        public boolean canHandle(Operation op) {
            return delegate.canHandle(op);
        }

        @Override
        public String getMimeType(Object result, Operation op) {
            return delegate.getMimeType(result, op);
        }

        @Override
        public String getCharset(Operation op) {
            return delegate.getCharset(op);
        }

        @Override
        public String getPreferredDisposition(Object result, Operation op) {
            return delegate.getPreferredDisposition(result, op);
        }

        @Override
        public String getAttachmentFileName(Object result, Operation op) {
            return delegate.getAttachmentFileName(result, op);
        }

        @Override
        public String[][] getHeaders(Object result, Operation op) {
            return responseHeaders(request, delegate.getHeaders(result, op));
        }

        @Override
        public void write(Object result, OutputStream output, Operation op) throws IOException {
            delegate.write(result, output, op);
        }
    }

    private static final class SoapCachePolicyResponse extends CachePolicyResponse implements SOAPAwareResponse {
        private final SOAPAwareResponse soap;

        SoapCachePolicyResponse(Request request, Response delegate, SOAPAwareResponse soap) {
            super(request, delegate);
            this.soap = soap;
        }

        @Override
        public String getBodyType() {
            return soap.getBodyType();
        }
    }

    private static String[][] responseHeaders(Request request, String[][] original) {
        if (request.getHttpRequest() == null
                || !Boolean.TRUE.equals(
                        request.getHttpRequest().getAttribute(SnapshotFactory.PRIVATE_REQUEST_ATTRIBUTE))
                || isAnonymousCapabilities(request)) {
            return original;
        }
        HttpServletResponse response = request.getHttpResponse();
        if (response != null) {
            // The dispatcher appends the returned headers. Remove any early or existing values first.
            response.setHeader(CACHE_CONTROL, null);
            response.setHeader(EXPIRES, null);
        }
        List<String[]> headers = new ArrayList<>();
        if (original != null) {
            for (String[] header : original) {
                if (!CACHE_CONTROL.equalsIgnoreCase(header[0]) && !EXPIRES.equalsIgnoreCase(header[0])) {
                    headers.add(header);
                }
            }
        }
        headers.add(new String[] {CACHE_CONTROL, CACHE_POLICY});
        return headers.toArray(String[][]::new);
    }
}
