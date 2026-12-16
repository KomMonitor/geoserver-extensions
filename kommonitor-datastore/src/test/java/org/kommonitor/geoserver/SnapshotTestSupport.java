/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.geoserver.ows.Dispatcher;
import org.geoserver.ows.Request;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.SimpleFeatureSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

abstract class SnapshotTestSupport {
    static final String TTL = "kommonitor.snapshot.cache.ttl-seconds";

    static final String MAX_ENTRIES = "kommonitor.snapshot.cache.max-entries";

    static final String MAX_FEATURES = "kommonitor.snapshot.cache.max-features";

    static final String NATIVE_SPEC = "*geometry:Polygon:srid=25832,ID:String,NAME:String,"
            + "validStartDate:Date,validEndDate:Date,DATE_2020_01_01:Double";

    static final String POLYGON =
            """
            "type":"Polygon","coordinates":[[[500000,5700000],[500010,5700000],[500010,5700010],[500000,5700000]]]"""
                    .strip();

    static final String RECORD = feature("native.record.7", "business-7");

    static final String GEOJSON = collection(RECORD);

    private final Map<String, String> originalProperties = new HashMap<>();

    private final List<DataStore> stores = new ArrayList<>();

    private final AtomicReference<Reply> reply = new AtomicReference<>(new Reply(200, GEOJSON));

    private final AtomicReference<Read> lastRead = new AtomicReference<>();

    private final AtomicInteger reads = new AtomicInteger();

    private HttpServer server;

    @BeforeEach
    void startFixture() throws IOException {
        for (String property : List.of(TTL, MAX_ENTRIES, MAX_FEATURES)) {
            originalProperties.put(property, System.getProperty(property));
            System.clearProperty(property);
        }
        SnapshotFactory.clearCache();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopFixture() {
        Dispatcher.REQUEST.remove();
        SecurityContextHolder.clearContext();
        if (server != null) {
            server.stop(0);
        }
        try {
            stores.forEach(DataStore::dispose);
        } finally {
            SnapshotFactory.clearCache();
            originalProperties.forEach((name, original) -> {
                if (original == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, original);
                }
            });
        }
    }

    Map<String, Object> parameters(String resourceType, boolean publicResource) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("dbtype", SnapshotFactory.DATASTORE_TYPE);
        parameters.put("baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/management");
        parameters.put("typeName", "joined");
        parameters.put("namespace", "urn:test:publication");
        parameters.put("resourceType", resourceType);
        parameters.put("resourceId", "logical-id");
        parameters.put("spatialUnitId", "space-id");
        parameters.put("publicResource", publicResource);
        parameters.put("nativeSpec", NATIVE_SPEC);
        parameters.put("nativeCrs", "EPSG:25832");
        return parameters;
    }

    DataStore datastore(Map<String, Object> parameters) throws IOException {
        DataStore store = new SnapshotFactory().createDataStore(parameters);
        stores.add(store);
        return store;
    }

    SimpleFeatureSource source(Map<String, Object> parameters) throws IOException {
        return datastore(parameters).getFeatureSource("joined");
    }

    void reply(int status, String body) {
        reply.set(new Reply(status, body));
    }

    Read lastRead() {
        return lastRead.get();
    }

    int reads() {
        return reads.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            lastRead.set(new Read(exchange.getRequestURI().toString(), authorization));
            reads.incrementAndGet();
            Reply response = reply.get();
            byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), body.length);
            exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }

    static <T> T inRequest(Authentication identity, SnapshotRead<T> read) throws IOException {
        Request request = OwsTestRequests.request("WFS", "GetFeature");
        Dispatcher.REQUEST.set(request);
        SecurityContextHolder.getContext().setAuthentication(identity);
        try {
            return read.get();
        } finally {
            Dispatcher.REQUEST.remove();
            SecurityContextHolder.clearContext();
        }
    }

    static JwtAuthenticationToken bearer(String issuer, String name, String value) {
        Jwt jwt = Jwt.withTokenValue(value)
                .header("alg", "RS256")
                .issuer(issuer)
                .subject(name)
                .build();
        return new JwtAuthenticationToken(jwt, List.of());
    }

    static String collection(String... records) {
        return "{\"type\":\"FeatureCollection\",\"features\":[" + String.join(",", records) + "]}";
    }

    static String feature(String id, String businessId) {
        return """
                {"type":"Feature","id":"%s","geometry":{%s},
                 "properties":{"ID":"%s","NAME":"District","validStartDate":"2020-01-01",
                               "validEndDate":null,"DATE_2020_01_01":null}}"""
                .formatted(id, POLYGON, businessId);
    }

    @FunctionalInterface
    interface SnapshotRead<T> {
        T get() throws IOException;
    }

    record Read(String path, String authorization) {}

    private record Reply(int status, String body) {}
}
