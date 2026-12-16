/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;
import org.geoserver.ows.Request;

final class OwsTestRequests {
    private OwsTestRequests() {}

    static Request request(String service, String operation) {
        Map<String, Object> attributes = new HashMap<>();
        HttpServletRequest http = mock(HttpServletRequest.class);
        when(http.getAttribute(anyString())).thenAnswer(call -> attributes.get(call.getArgument(0, String.class)));
        doAnswer(call -> {
                    attributes.put(call.getArgument(0, String.class), call.getArgument(1));
                    return null;
                })
                .when(http)
                .setAttribute(anyString(), any());
        doAnswer(call -> {
                    attributes.remove(call.getArgument(0, String.class));
                    return null;
                })
                .when(http)
                .removeAttribute(anyString());
        Request request = new Request();
        request.setPath("ows");
        request.setService(service);
        request.setRequest(operation);
        request.setHttpRequest(http);
        return request;
    }
}
