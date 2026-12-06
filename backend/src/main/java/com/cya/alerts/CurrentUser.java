package com.cya.alerts;

import org.springframework.stereotype.Component;

/**
 * Who the request is for. Cya has one user today (id 1, created by V10); every saved-search and subscription query
 * goes through here, so multi-user needs only a login that sets this per request.
 */
@Component
public class CurrentUser {

    public static final long DEFAULT_USER = 1;

    public long id() {
        return DEFAULT_USER;
    }
}
