/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.geoserver.ows.Dispatcher;
import org.geoserver.ows.Request;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.DataStoreFactorySpi;
import org.geotools.api.data.FeatureReader;
import org.geotools.api.data.Query;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geotools.api.feature.type.AttributeDescriptor;
import org.geotools.api.feature.type.GeometryDescriptor;
import org.geotools.api.feature.type.Name;
import org.geotools.api.filter.sort.SortBy;
import org.geotools.api.filter.sort.SortOrder;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.data.DataUtilities;
import org.geotools.data.geojson.GeoJSONReader;
import org.geotools.data.simple.SimpleFeatureCollection;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.data.store.ContentDataStore;
import org.geotools.data.store.ContentEntry;
import org.geotools.data.store.ContentFeatureSource;
import org.geotools.feature.NameImpl;
import org.geotools.feature.simple.SimpleFeatureBuilder;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.CRS;
import org.json.JSONArray;
import org.json.JSONObject;
import org.locationtech.jts.geom.Geometry;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.AbstractOAuth2TokenAuthenticationToken;

/** Publishes a read-only Data Management resource using its registered native descriptor. */
public final class SnapshotFactory implements DataStoreFactorySpi {
    static final String DATASTORE_TYPE = "kommonitor-http";

    static final String PRIVATE_REQUEST_ATTRIBUTE = SnapshotFactory.class.getName() + ".private";

    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static final Map<SnapshotKey, CacheEntry> CACHE = new LinkedHashMap<>(16, 0.75f, true);

    private static final String REQUEST_SNAPSHOTS = SnapshotFactory.class.getName() + ".snapshots";

    @Override
    public String getDisplayName() {
        return "KomMonitor authorised HTTP resource";
    }

    @Override
    public String getDescription() {
        return "Read-only request snapshot using existing Data Management reads";
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public boolean canProcess(Map<String, ?> parameters) {
        return DATASTORE_TYPE.equals(parameters.get("dbtype"));
    }

    @Override
    public Param[] getParametersInfo() {
        List<Param> parameters = new ArrayList<>();
        parameters.add(new Param("dbtype", String.class, "Datastore type", true, DATASTORE_TYPE));
        List<String> required =
                List.of("baseUrl", "typeName", "namespace", "resourceType", "resourceId", "nativeSpec", "nativeCrs");
        for (String key : required) {
            parameters.add(new Param(key, String.class, "Nonpersonal publication binding " + key, true));
        }
        parameters.add(new Param("spatialUnitId", String.class, "Required indicator spatial unit ID", false));
        parameters.add(new Param(
                "publicResource", Boolean.class, "Use explicit public DM read without identity", false, false));
        parameters.add(new Param("readMode", String.class, "Existing UNDATED or DATED DM read", false, "UNDATED"));
        parameters.add(new Param("date", String.class, "Required ISO local date for DATED read", false));
        return parameters.toArray(Param[]::new);
    }

    @Override
    public DataStore createDataStore(Map<String, ?> parameters) throws IOException {
        return new Store(new Binding(parameters));
    }

    @Override
    public DataStore createNewDataStore(Map<String, ?> parameters) throws IOException {
        throw new IOException("Read-only datastore");
    }

    private static String required(Map<String, ?> parameters, String key) throws IOException {
        Object value = parameters.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IOException("Missing publication binding " + key);
        }
        return text;
    }

    private static String segment(String text) throws IOException {
        if (!text.matches("[A-Za-z0-9_-]+")) {
            throw new IOException("Invalid logical resource ID");
        }
        return text;
    }

    private static final class Binding {
        private final BindingKey key;

        private final SimpleFeatureType schema;

        Binding(Map<String, ?> parameters) throws IOException {
            String name = segment(required(parameters, "typeName"));
            String namespace = required(parameters, "namespace");
            String path = resourcePath(parameters);
            boolean publicResource = Boolean.parseBoolean(String.valueOf(parameters.get("publicResource")));
            URI uri = readUri(required(parameters, "baseUrl"), path, publicResource);
            String nativeSpec = required(parameters, "nativeSpec");
            String nativeCrs = required(parameters, "nativeCrs");
            key = new BindingKey(uri, name, namespace, nativeSpec, nativeCrs, publicResource);
            schema = nativeSchema(key);
        }

        private static String resourcePath(Map<String, ?> parameters) throws IOException {
            String resource = segment(required(parameters, "resourceId"));
            String path =
                    switch (required(parameters, "resourceType")) {
                        case "SPATIAL_UNIT" -> "/spatial-units/" + resource + "/allFeatures";
                        case "GEORESOURCE" -> "/georesources/" + resource + "/allFeatures";
                        case "INDICATOR" ->
                            "/indicators/" + resource + "/" + segment(required(parameters, "spatialUnitId"));
                        default -> throw new IOException("Unknown logical resource type");
                    };
            String mode = parameters.containsKey("readMode") ? required(parameters, "readMode") : "UNDATED";
            if (mode.equals("DATED")) {
                try {
                    LocalDate date = LocalDate.parse(required(parameters, "date"));
                    return path.replace("/allFeatures", "") + "/" + date.getYear() + "/" + date.getMonthValue() + "/"
                            + date.getDayOfMonth();
                } catch (DateTimeParseException invalid) {
                    throw new IOException("Invalid DM read date", invalid);
                }
            }
            if (!mode.equals("UNDATED") || parameters.containsKey("date")) {
                throw new IOException("Invalid DM read mode/date");
            }
            return path;
        }

        private static URI readUri(String baseUrl, String path, boolean publicResource) throws IOException {
            try {
                URI base = URI.create(baseUrl);
                String scheme = base.getScheme();
                if (!("http".equals(scheme) || "https".equals(scheme))
                        || base.getHost() == null
                        || base.getUserInfo() != null
                        || base.getRawQuery() != null
                        || base.getRawFragment() != null) {
                    throw new IOException("Invalid trusted DM base URL");
                }
                return URI.create(base.toASCIIString().replaceAll("/+$", "") + (publicResource ? "/public" : "") + path
                        + "?simplifyGeometries=original");
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid trusted DM base URL", invalid);
            }
        }

        private static SimpleFeatureType nativeSchema(BindingKey key) throws IOException {
            try {
                SimpleFeatureType registered = DataUtilities.createType(key.namespace(), key.name(), key.nativeSpec());
                CoordinateReferenceSystem crs = CRS.decode(key.nativeCrs());
                if (registered.getGeometryDescriptor() == null
                        || registered.getCoordinateReferenceSystem() == null
                        || !CRS.equalsIgnoreMetadata(crs, registered.getCoordinateReferenceSystem())) {
                    throw new IOException("Native descriptor/CRS mismatch");
                }
                // Data Management coordinates are XY. GeoTools owns axis-aware reprojection.
                return SimpleFeatureTypeBuilder.retype(registered, CRS.decode(key.nativeCrs(), true));
            } catch (IOException invalid) {
                throw invalid;
            } catch (Exception invalid) {
                throw new IOException("Invalid native publication descriptor", invalid);
            }
        }
    }

    private record BindingKey(
            URI uri, String name, String namespace, String nativeSpec, String nativeCrs, boolean publicResource) {}

    private record Identity(String origin, String issuer, String subject, String name) {}

    private record SnapshotKey(BindingKey binding, Identity identity) {}

    private record CacheEntry(long expiresAt, List<SimpleFeature> features) {}

    static final class SnapshotReadException extends IOException {
        SnapshotReadException(String message) {
            super(message);
        }

        SnapshotReadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class Store extends ContentDataStore {
        private final Binding binding;

        Store(Binding binding) {
            this.binding = binding;
            setNamespaceURI(binding.key.namespace());
        }

        @Override
        protected List<Name> createTypeNames() {
            return List.of(new NameImpl(binding.key.namespace(), binding.key.name()));
        }

        @Override
        protected ContentFeatureSource createFeatureSource(ContentEntry entry) {
            return new Source(entry, binding);
        }
    }

    private static final class Source extends ContentFeatureSource {
        private final Binding binding;

        Source(ContentEntry entry, Binding binding) {
            super(entry, Query.ALL);
            this.binding = binding;
        }

        @Override
        protected SimpleFeatureType buildFeatureType() {
            return binding.schema;
        }

        private List<SimpleFeature> snapshot() throws IOException {
            Request context = Dispatcher.REQUEST.get();
            if (context == null || context.getHttpRequest() == null) {
                throw new SnapshotReadException("No OWS request context");
            }
            HttpServletRequest http = context.getHttpRequest();
            if (binding.key.publicResource()) {
                return snapshot(http, new SnapshotKey(binding.key, null), null);
            }
            http.setAttribute(PRIVATE_REQUEST_ATTRIBUTE, Boolean.TRUE);
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()) {
                if (auth instanceof AbstractOAuth2TokenAuthenticationToken<?> bearer) {
                    String token = bearer.getToken().getTokenValue();
                    if (token != null) {
                        Identity identity = bearerIdentity(bearer, token);
                        return snapshot(http, new SnapshotKey(binding.key, identity), token);
                    }
                }
                if (auth instanceof OAuth2AuthenticationToken oidc) {
                    String token = BrowserBridge.token(oidc);
                    if (token != null) {
                        Identity identity =
                                new Identity("oidc", oidc.getAuthorizedClientRegistrationId(), null, auth.getName());
                        return snapshot(http, new SnapshotKey(binding.key, identity), token);
                    }
                }
            }
            throw new SnapshotReadException("No validated personal token context");
        }

        private static Identity bearerIdentity(AbstractOAuth2TokenAuthenticationToken<?> authentication, String token) {
            Map<String, Object> claims = authentication.getTokenAttributes();
            String issuer = Objects.toString(claims.get("iss"), "");
            String subject = Objects.toString(claims.get("sub"), "");
            if (issuer.isBlank() || subject.isBlank()) {
                // A credential fingerprint keeps an incomplete token identity from sharing another token's snapshot.
                return new Identity("bearer-token", null, fingerprint(token), authentication.getName());
            }
            return new Identity("bearer", issuer, subject, authentication.getName());
        }

        private List<SimpleFeature> snapshot(HttpServletRequest http, SnapshotKey key, String token)
                throws IOException {
            synchronized (http) {
                Map<SnapshotKey, List<SimpleFeature>> snapshots = requestSnapshots(http);
                List<SimpleFeature> features = snapshots.get(key);
                if (features == null) {
                    features = loadCache(key);
                    if (features == null) {
                        features = readSnapshot(binding, token);
                        saveCache(key, features);
                    }
                    snapshots.put(key, features);
                }
                return features;
            }
        }

        @Override
        protected int getCountInternal(Query query) throws IOException {
            return (int) snapshot().stream()
                    .filter(feature -> query.getFilter().evaluate(feature))
                    .count();
        }

        @Override
        protected ReferencedEnvelope getBoundsInternal(Query query) throws IOException {
            ReferencedEnvelope bounds = new ReferencedEnvelope(binding.schema.getCoordinateReferenceSystem());
            for (SimpleFeature feature : snapshot()) {
                if (query.getFilter().evaluate(feature) && feature.getDefaultGeometry() instanceof Geometry geometry) {
                    bounds.expandToInclude(geometry.getEnvelopeInternal());
                }
            }
            return bounds;
        }

        @Override
        protected FeatureReader<SimpleFeatureType, SimpleFeature> getReaderInternal(Query query) throws IOException {
            List<SimpleFeature> selected = new ArrayList<>();
            for (SimpleFeature feature : snapshot()) {
                if (query.getFilter().evaluate(feature)) {
                    selected.add(feature);
                }
            }
            SortBy[] sort = query.getSortBy();
            if (sort != null && sort.length > 0) {
                selected.sort((left, right) -> compare(left, right, sort));
            }
            Iterator<SimpleFeature> iterator = selected.iterator();
            return new FeatureReader<>() {
                @Override
                public SimpleFeatureType getFeatureType() {
                    return binding.schema;
                }

                @Override
                public boolean hasNext() {
                    return iterator.hasNext();
                }

                @Override
                public SimpleFeature next() {
                    return defensiveCopy(iterator.next());
                }

                @Override
                public void close() {}
            };
        }

        private static SimpleFeature defensiveCopy(SimpleFeature source) {
            SimpleFeature copy = SimpleFeatureBuilder.copy(source);
            for (int index = 0; index < copy.getAttributeCount(); index++) {
                copy.setAttribute(index, DataUtilities.duplicate(source.getAttribute(index)));
            }
            return copy;
        }

        @SuppressWarnings("unchecked")
        private static int compare(SimpleFeature left, SimpleFeature right, SortBy[] sort) {
            for (SortBy criterion : sort) {
                if (criterion == null || criterion == SortBy.NATURAL_ORDER || criterion == SortBy.REVERSE_ORDER) {
                    continue;
                }
                Object a = criterion.getPropertyName().evaluate(left);
                Object b = criterion.getPropertyName().evaluate(right);
                int result = a == b ? 0 : a == null ? -1 : b == null ? 1 : ((Comparable<Object>) a).compareTo(b);
                if (result != 0) {
                    return criterion.getSortOrder() == SortOrder.DESCENDING ? -result : result;
                }
            }
            return 0;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<SnapshotKey, List<SimpleFeature>> requestSnapshots(HttpServletRequest http) {
        Map<SnapshotKey, List<SimpleFeature>> snapshots =
                (Map<SnapshotKey, List<SimpleFeature>>) http.getAttribute(REQUEST_SNAPSHOTS);
        if (snapshots == null) {
            snapshots = new HashMap<>();
            http.setAttribute(REQUEST_SNAPSHOTS, snapshots);
        }
        return snapshots;
    }

    private static String fingerprint(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static List<SimpleFeature> readSnapshot(Binding binding, String token) throws IOException {
        String body = fetch(binding.key.uri(), token);
        try {
            JSONArray records = validateSnapshot(body, binding.schema);
            return materialize(body, records, binding.schema);
        } catch (SnapshotReadException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new SnapshotReadException("Invalid DM snapshot", invalid);
        }
    }

    private static String fetch(URI uri, String token) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response;
        try {
            response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException timeout) {
            throw new SnapshotReadException("Data Management read timed out", timeout);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new SnapshotReadException("DM read interrupted", stopped);
        } catch (IOException failure) {
            throw new SnapshotReadException("Data Management read failed", failure);
        }
        if (response.statusCode() != 200) {
            throw new SnapshotReadException("Data Management read failed with status " + response.statusCode());
        }
        return response.body();
    }

    private static JSONArray validateSnapshot(String body, SimpleFeatureType schema) throws Exception {
        JSONObject json = new JSONObject(body);
        if (!"FeatureCollection".equals(json.optString("type"))) {
            throw new SnapshotReadException("Expected DM FeatureCollection");
        }
        if (json.has("crs") && !json.isNull("crs")) {
            String declared =
                    json.getJSONObject("crs").getJSONObject("properties").getString("name");
            if (!CRS.equalsIgnoreMetadata(CRS.decode(declared, true), schema.getCoordinateReferenceSystem())) {
                throw new SnapshotReadException("DM CRS differs from publication binding");
            }
        }
        Set<String> allowed = new HashSet<>();
        for (AttributeDescriptor descriptor : schema.getAttributeDescriptors()) {
            if (!(descriptor instanceof GeometryDescriptor)) {
                allowed.add(descriptor.getLocalName());
            }
        }
        JSONArray records = json.getJSONArray("features");
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.getJSONObject(i);
            if (!"Feature".equals(record.optString("type"))
                    || !record.has("id")
                    || record.isNull("id")
                    || !ids.add(record.get("id").toString())) {
                throw new SnapshotReadException("DM identity/property descriptor mismatch");
            }
            JSONObject properties = record.getJSONObject("properties");
            if (!allowed.containsAll(properties.keySet())) {
                throw new SnapshotReadException("DM identity/property descriptor mismatch");
            }
            validateProperties(properties, schema);
        }
        return records;
    }

    private static void validateProperties(JSONObject properties, SimpleFeatureType schema) throws IOException {
        for (String property : properties.keySet()) {
            if (properties.isNull(property)) {
                continue;
            }
            Object value = properties.get(property);
            Class<?> type = schema.getDescriptor(property).getType().getBinding();
            if ((Number.class.isAssignableFrom(type) && !(value instanceof Number))
                    || (type == String.class && !(value instanceof String))
                    || (type == Boolean.class && !(value instanceof Boolean))
                    || (Date.class.isAssignableFrom(type) && !(value instanceof String))) {
                throw new SnapshotReadException("DM property value differs from publication type");
            }
        }
    }

    private static List<SimpleFeature> materialize(String body, JSONArray records, SimpleFeatureType schema)
            throws IOException {
        List<SimpleFeature> features = new ArrayList<>();
        try (GeoJSONReader reader = new GeoJSONReader(body)) {
            reader.setSchema(schema);
            reader.setIdStrategy(GeoJSONReader.IdStrategy.PROVIDED);
            reader.setGuessingDates(false);
            SimpleFeatureCollection collection = reader.getFeatures();
            try (SimpleFeatureIterator iterator = collection.features()) {
                while (iterator.hasNext()) {
                    if (features.size() >= records.length()) {
                        throw new SnapshotReadException("Incomplete DM snapshot");
                    }
                    JSONObject properties =
                            records.getJSONObject(features.size()).getJSONObject("properties");
                    features.add(normalize(iterator.next(), properties, schema));
                }
            }
        }
        if (features.size() != records.length()) {
            throw new SnapshotReadException("Incomplete DM snapshot");
        }
        return List.copyOf(features);
    }

    private static SimpleFeature normalize(SimpleFeature feature, JSONObject properties, SimpleFeatureType schema)
            throws IOException {
        Object geometry = feature.getDefaultGeometry();
        if (geometry != null
                && !schema.getGeometryDescriptor().getType().getBinding().isInstance(geometry)) {
            throw new SnapshotReadException("DM geometry differs from publication binding");
        }
        // The reader can append a geometry alias. Preserve the registered names and the wire record ID.
        SimpleFeatureBuilder canonical = new SimpleFeatureBuilder(schema);
        for (AttributeDescriptor descriptor : schema.getAttributeDescriptors()) {
            Object value = descriptor instanceof GeometryDescriptor
                    ? geometry
                    : feature.getAttribute(descriptor.getLocalName());
            canonical.add(value);
        }
        SimpleFeature normalized = canonical.buildFeature(feature.getID());
        for (String property : properties.keySet()) {
            if (!properties.isNull(property) && normalized.getAttribute(property) == null) {
                throw new SnapshotReadException("DM property conversion lost a value");
            }
        }
        return normalized;
    }

    private static List<SimpleFeature> loadCache(SnapshotKey key) {
        if (cacheTtlNanos() == 0) {
            return null;
        }
        synchronized (CACHE) {
            CacheEntry entry = CACHE.get(key);
            if (entry == null) {
                return null;
            }
            if (entry.expiresAt() - System.nanoTime() <= 0) {
                CACHE.remove(key);
                return null;
            }
            return entry.features();
        }
    }

    private static void saveCache(SnapshotKey key, List<SimpleFeature> features) {
        long ttl = cacheTtlNanos();
        int maxEntries = cacheInt("kommonitor.snapshot.cache.max-entries", 256, 4096);
        int maxFeatures = cacheInt("kommonitor.snapshot.cache.max-features", 10000, 1000000);
        if (ttl == 0 || maxEntries == 0 || features.size() > maxFeatures) {
            return;
        }
        synchronized (CACHE) {
            CACHE.put(key, new CacheEntry(System.nanoTime() + ttl, features));
            while (CACHE.size() > maxEntries) {
                CACHE.remove(CACHE.keySet().iterator().next());
            }
        }
    }

    static long cacheTtlNanos() {
        return Duration.ofSeconds(cacheInt("kommonitor.snapshot.cache.ttl-seconds", 15, 30))
                .toNanos();
    }

    private static int cacheInt(String name, int fallback, int max) {
        try {
            return Math.max(0, Math.min(max, Integer.parseInt(System.getProperty(name, String.valueOf(fallback)))));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    static void clearCache() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }
}
