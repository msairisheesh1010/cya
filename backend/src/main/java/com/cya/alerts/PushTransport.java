package com.cya.alerts;

import java.io.IOException;
import java.net.URI;
import java.util.Map;

/** Sends one encrypted push message to a push service; replaced by a fake in tests. */
@FunctionalInterface
public interface PushTransport {

    /** @return the HTTP status and response body (push services explain errors there) */
    Response post(URI endpoint, Map<String, String> headers, byte[] body) throws IOException, InterruptedException;

    record Response(int status, String body) {}
}
