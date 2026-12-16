/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.CatalogInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.PublishedInfo;
import org.geoserver.catalog.ResourceInfo;
import org.geoserver.catalog.util.CloseableIterator;
import org.geoserver.ows.Dispatcher;
import org.geoserver.ows.Request;
import org.geoserver.security.decorators.DecoratingFeatureTypeInfo;
import org.geoserver.security.decorators.DecoratingLayerGroupInfo;
import org.geoserver.security.decorators.DecoratingLayerInfo;
import org.geotools.api.data.Query;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Decorates the secured, advertised, workspace-filtered catalog for a single capabilities request. The WMS and WFS
 * serializers retain ownership of XML, namespaces, axes and versions.
 */
public final class CatalogProjection implements BeanPostProcessor {
    private static final Logger LOG = LoggerFactory.getLogger(CatalogProjection.class);

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
        if (!"localWorkspaceCatalog".equals(name) || !(bean instanceof Catalog catalog)) {
            return bean;
        }
        return Proxy.newProxyInstance(
                Catalog.class.getClassLoader(), new Class<?>[] {Catalog.class}, (proxy, method, args) -> {
                    final Object result;
                    try {
                        result = method.invoke(catalog, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                    Request request = Dispatcher.REQUEST.get();
                    if (request == null
                            || !"GetCapabilities".equalsIgnoreCase(request.getRequest())
                            || !("WMS".equalsIgnoreCase(request.getService())
                                    || "WFS".equalsIgnoreCase(request.getService()))) {
                        return result;
                    }
                    HttpServletRequest http = request.getHttpRequest();
                    String key = CatalogProjection.class.getName();
                    Projection projection;
                    synchronized (http) {
                        projection = (Projection) http.getAttribute(key);
                        if (projection == null) {
                            projection = new Projection(catalog);
                            http.setAttribute(key, projection);
                        }
                    }
                    return projection.result(result);
                });
    }

    static boolean isKommonitor(FeatureTypeInfo feature) {
        return feature.getStore() != null
                && SnapshotFactory.DATASTORE_TYPE.equals(
                        feature.getStore().getConnectionParameters().get("dbtype"));
    }

    private static boolean isKommonitor(LayerInfo layer) {
        return layer.getResource() instanceof FeatureTypeInfo feature && isKommonitor(feature);
    }

    private static boolean hasKommonitorChild(LayerGroupInfo group) {
        for (PublishedInfo child : group.getLayers()) {
            if (child instanceof LayerInfo layer && isKommonitor(layer)) {
                return true;
            }
        }
        return false;
    }

    private static String displayName(Object value) {
        if (value instanceof PublishedInfo published) {
            return published.prefixedName();
        }
        return ((FeatureTypeInfo) value).prefixedName();
    }

    private static String reason(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && !isSafeReason(cause)) {
            cause = cause.getCause();
        }
        if (isSafeReason(cause)) {
            return cause.getMessage();
        }
        // Parser and transport messages may contain response content or request details.
        return cause.getClass().getSimpleName();
    }

    private static boolean isSafeReason(Throwable cause) {
        return cause instanceof SnapshotFactory.SnapshotReadException || cause instanceof InvalidExtentException;
    }

    private static final class InvalidExtentException extends IllegalStateException {
        InvalidExtentException(String reason) {
            super(reason);
        }
    }

    private static final class Projection {
        private final Catalog catalog;

        private final Map<String, Optional<Object>> cache = new HashMap<>();

        private final Set<String> visiting = new HashSet<>();

        Projection(Catalog catalog) {
            this.catalog = catalog;
        }

        synchronized Object result(Object value) {
            if (value instanceof CloseableIterator<?> iterator) {
                return projectIterator(iterator);
            }
            if (value instanceof List<?> list) {
                List<Object> projected = new ArrayList<>();
                for (Object item : list) {
                    Object visible = result(item);
                    if (visible != null) {
                        projected.add(visible);
                    }
                }
                return projected;
            }
            if (value instanceof FeatureTypeInfo feature) {
                return projectEntry(feature, "feature:" + feature.getId());
            }
            if (value instanceof LayerInfo layer) {
                return projectEntry(layer, "layer:" + layer.getId());
            }
            if (value instanceof LayerGroupInfo group) {
                return projectEntry(group, "group:" + group.getId());
            }
            return value;
        }

        private CloseableIterator<Object> projectIterator(CloseableIterator<?> iterator) {
            return new CloseableIterator<>() {
                private Object next;

                private boolean ready;

                @Override
                public boolean hasNext() {
                    while (!ready && iterator.hasNext()) {
                        next = result(iterator.next());
                        ready = next != null;
                    }
                    return ready;
                }

                @Override
                public Object next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    Object item = next;
                    next = null;
                    ready = false;
                    return item;
                }

                @Override
                public void close() {
                    iterator.close();
                }
            };
        }

        private Object projectEntry(CatalogInfo entry, String key) {
            Optional<Object> cached = cache.get(key);
            if (cached != null) {
                return cached.orElse(null);
            }
            if (!visiting.add(key)) {
                throw new IllegalStateException("Recursive catalog group");
            }
            try {
                Object projected = project(entry);
                cache.put(key, Optional.ofNullable(projected));
                return projected;
            } catch (Exception failure) {
                if (entry instanceof FeatureTypeInfo feature && isKommonitor(feature)
                        || entry instanceof LayerInfo layer && isKommonitor(layer)
                        || entry instanceof LayerGroupInfo group && hasKommonitorChild(group)) {
                    LOG.warn(
                            "Hiding catalog entry {} because its authorised snapshot is unavailable: {}",
                            displayName(entry),
                            reason(failure));
                    cache.put(key, Optional.empty());
                    return null;
                }
                throw new IllegalStateException("Catalog projection failed", failure);
            } finally {
                visiting.remove(key);
            }
        }

        private Object project(CatalogInfo entry) {
            try {
                if (entry instanceof FeatureTypeInfo feature) {
                    return projectFeature(feature);
                }
                if (entry instanceof LayerInfo layer) {
                    return projectLayer(layer);
                }
                return projectGroup((LayerGroupInfo) entry);
            } catch (Exception failure) {
                throw new IllegalStateException("No authorised catalog extent", failure);
            }
        }

        private static FeatureTypeInfo projectFeature(FeatureTypeInfo feature) throws Exception {
            if (!isKommonitor(feature)) {
                return feature;
            }
            ReferencedEnvelope bounds = feature.getFeatureSource(null, null).getBounds(Query.ALL);
            if (bounds == null) {
                throw new InvalidExtentException("Authorised snapshot did not supply bounds");
            }
            if (bounds.isEmpty()) {
                return null;
            }
            // REST can omit nativeCRS. The source schema supplies the CRS in that case.
            CoordinateReferenceSystem nativeCrs = feature.getNativeCRS();
            if (nativeCrs == null) {
                nativeCrs = feature.getFeatureType().getCoordinateReferenceSystem();
            }
            if (bounds.getCoordinateReferenceSystem() == null || nativeCrs == null) {
                throw new InvalidExtentException("Missing snapshot/source CRS");
            }
            ReferencedEnvelope nativeBounds = bounds.transform(nativeCrs, true);
            ReferencedEnvelope geographic = bounds.transform(DefaultGeographicCRS.WGS84, true);
            return new DecoratingFeatureTypeInfo(feature) {
                @Override
                public ReferencedEnvelope getNativeBoundingBox() {
                    return new ReferencedEnvelope(nativeBounds);
                }

                @Override
                public ReferencedEnvelope getLatLonBoundingBox() {
                    return new ReferencedEnvelope(geographic);
                }

                @Override
                public ReferencedEnvelope boundingBox() {
                    return new ReferencedEnvelope(nativeBounds);
                }
            };
        }

        private LayerInfo projectLayer(LayerInfo layer) {
            ResourceInfo original = layer.getResource();
            ResourceInfo resource = (ResourceInfo) result(original);
            if (resource == null) {
                return null;
            }
            if (resource == original) {
                return layer;
            }
            return new DecoratingLayerInfo(layer) {
                @Override
                public ResourceInfo getResource() {
                    return resource;
                }
            };
        }

        private LayerGroupInfo projectGroup(LayerGroupInfo group) throws Exception {
            List<PublishedInfo> children = new ArrayList<>();
            CoordinateReferenceSystem target = group.getBounds().getCoordinateReferenceSystem();
            if (target == null) {
                throw new InvalidExtentException("Missing group CRS");
            }
            ReferencedEnvelope union = new ReferencedEnvelope(target);
            for (PublishedInfo child : group.getLayers()) {
                PublishedInfo projected = projectGroupChild(child);
                if (projected == null) {
                    continue;
                }
                ReferencedEnvelope bounds = projected instanceof LayerInfo layer
                        ? layer.getResource().boundingBox()
                        : ((LayerGroupInfo) projected).getBounds();
                if (bounds == null || bounds.isEmpty() || bounds.getCoordinateReferenceSystem() == null) {
                    LOG.warn(
                            "Hiding group child {} because its projected extent is unavailable",
                            displayName(projected));
                    continue;
                }
                union.expandToInclude(bounds.transform(target, true));
                children.add(projected);
            }
            if (children.isEmpty()) {
                return null;
            }
            List<PublishedInfo> projectedChildren = List.copyOf(children);
            return new DecoratingLayerGroupInfo(group) {
                @Override
                public ReferencedEnvelope getBounds() {
                    return new ReferencedEnvelope(union);
                }

                @Override
                public List<PublishedInfo> getLayers() {
                    return projectedChildren;
                }
            };
        }

        private PublishedInfo projectGroupChild(PublishedInfo child) {
            // Resolve through the outer catalog so group bounds use only advertised, secured children.
            PublishedInfo visible =
                    child instanceof LayerInfo ? catalog.getLayer(child.getId()) : catalog.getLayerGroup(child.getId());
            if (visible == null || !visible.isAdvertised() || !visible.isEnabled()) {
                return null;
            }
            try {
                return (PublishedInfo) result(visible);
            } catch (IllegalStateException unavailable) {
                if (visible instanceof LayerInfo layer && isKommonitor(layer)) {
                    LOG.warn(
                            "Hiding group child {} because its authorised snapshot is unavailable: {}",
                            displayName(visible),
                            reason(unavailable));
                    return null;
                }
                throw unavailable;
            }
        }
    }
}
