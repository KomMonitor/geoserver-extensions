# KomMonitor GeoServer datastore

This module provides a read-only GeoTools datastore for the KomMonitor Data
Management read endpoints. It targets GeoServer 3.0.2, GeoTools 35.2, the
GeoServer OIDC extension 3.0.2, and Java 17.

## Build

The Maven build uses the official OSGeo repository and keeps GeoServer,
GeoTools, and the OIDC extension as provided dependencies.

    mvn -B verify

This runs the JUnit tests and checks Java formatting. To apply the formatter before verifying, run:

    mvn spotless:apply

Extract the GeoServer 3.0.2 distribution and set `GEOSERVER_HOME` to its
directory. Install the matching GeoServer 3.0.2 OIDC plugin by extracting its
JARs into `$GEOSERVER_HOME/webapps/geoserver/WEB-INF/lib` before compiling.

    sh build.sh "$GEOSERVER_HOME"

The offline build produces `build/kommonitor-datastore.jar`. Install the JAR in
`WEB-INF/lib` of the matching GeoServer distribution.

## Store parameters

Each datastore binds one logical resource.

- `dbtype` is `kommonitor-http`.
- `baseUrl` is the trusted Data Management base URL ending in `/management`.
- `typeName` and `namespace` identify the published native feature type.
- `resourceType` is `SPATIAL_UNIT`, `GEORESOURCE`, or `INDICATOR`.
- `resourceId` identifies the logical resource. An indicator also requires `spatialUnitId`.
- `nativeSpec` is the complete native GeoTools feature descriptor and `nativeCrs` is its EPSG code.
- `publicResource` defaults to `false`. `true` selects the public Data Management
  endpoint without a personal identity.
- `readMode` defaults to `UNDATED`. `DATED` requires `date` in `YYYY-MM-DD` format.

The publisher must provide the complete native descriptor. The datastore reads
the schema from the publication binding and the rows from Data Management.

## Security model

Personal reads use the authenticated Spring Security context. JWT bearer
requests use the validated token. Browser OIDC requests use Spring Security's
`OAuth2AuthorizedClientManager` and refresh-token provider. A failed refresh
causes the read to fail closed. The bounded in-memory client store removes the
authorized client at logout and when the HTTP session ends, including timeout
and invalidation. Sessions for the same principal and client registration share
one stored client. Ending any of those sessions removes that client, and
subsequent reads from the other sessions fail closed until the user signs in
again.

GetCapabilities hides a KomMonitor layer whose snapshot the current identity
cannot read. Group bounds include only visible children. GetMap and GetFeature
requests for an unreadable private layer fail closed.

## HTTP cache policy

A `kommonitor-http` feature type is private unless `publicResource` is true.
For WMS and WFS, the extension replaces existing `Cache-Control` and `Expires`
headers with `Cache-Control: private, no-store` in the following cases.

- A layer name in `LAYERS`, `QUERY_LAYERS`, `LAYER`, `TYPENAME`, or `TYPENAMES`
  matches a private layer or a group containing one, including nested groups.
  Parameter names are case-insensitive. Layer names match by qualified or local
  name, including in comma-separated lists and WFS 2.0 parenthesized lists.
- The raw catalog contains a private layer and the request is an authenticated
  GetCapabilities or an operation without usable layer names, such as an XML
  POST. The extension leaves the request body to GeoServer.
- A private snapshot is requested during processing, even if the request was
  classified earlier.

The early policy covers errors before normal response handling. Anonymous
GetCapabilities and resolved services outside WMS and WFS retain GeoServer's
headers. An unresolved request on the general OWS endpoint may receive the
private policy until GeoServer identifies its service and operation. Requests
naming only public or unrelated layers keep the normal policy unless they
request a private snapshot.

## Snapshot cache

Successful snapshots use an in-memory cache keyed by the publication binding
and authenticated identity. Public bindings use no identity. Errors are never
cached. The default TTL is 15 seconds and is capped at 30 seconds. Set
`-Dkommonitor.snapshot.cache.ttl-seconds=0` to disable sharing across requests.
`kommonitor.snapshot.cache.max-entries` caps the number of cached snapshots.
`kommonitor.snapshot.cache.max-features` caps the feature count per cached
snapshot. A cached snapshot can remain available for up to its TTL after a
Data Management permission change.

## Limits

Disable GeoWebCache tile caching for `kommonitor-http` layers, including tile
caching through layer groups. Its tile keys do not distinguish viewer identities.

The unit tests simulate Data Management responses on loopback and exercise
Spring's refresh provider with a mocked token response client. Verifying
identity-provider refresh and session expiry with GeoServer requires an
integrated deployment.

## License

GPL-2.0-or-later. See [LICENSE](LICENSE).
