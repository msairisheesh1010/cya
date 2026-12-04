package com.cya.discovery;

import java.net.URI;
import java.util.List;

/**
 * Loads a page in a real browser and reports what it requested. Career sites that render client-side (an empty
 * HTML shell plus JavaScript that calls Workday, Phenom, Eightfold...) only reveal their platform this way.
 */
public interface BrowserCapture {

    /** @param requests every URL the page requested while loading (XHR/fetch, scripts, frames) */
    record Capture(URI finalUrl, String html, List<String> requests) {}

    Capture capture(URI url) throws Exception;
}
