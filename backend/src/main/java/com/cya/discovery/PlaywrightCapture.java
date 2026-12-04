package com.cya.discovery;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.WaitUntilState;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Headless Chromium via Playwright, used only when adding a company and plain HTML gave no answer (never on
 * polls). One page load at a time: a browser is heavy, and adding companies is rare. Playwright downloads
 * Chromium on first use.
 */
@Component
public class PlaywrightCapture implements BrowserCapture {

    private static final int MAX_REQUESTS = 2000;
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public Capture capture(URI url) {
        lock.lock();
        try (Playwright pw = Playwright.create();
             Browser browser = pw.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true))) {
            Page page = browser.newContext().newPage();
            List<String> requests = Collections.synchronizedList(new ArrayList<>());
            page.onRequest(r -> {
                if (requests.size() < MAX_REQUESTS) requests.add(r.url());
            });
            page.navigate(url.toString(), new Page.NavigateOptions().setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.LOAD));
            try {
                // client-side apps call their job API after load; give them a moment, but don't wait forever
                page.waitForLoadState(com.microsoft.playwright.options.LoadState.NETWORKIDLE,
                        new Page.WaitForLoadStateOptions().setTimeout(10_000));
            } catch (RuntimeException ignored) {
                // a page that never goes idle (analytics beacons) still has what we need
            }
            return new Capture(URI.create(page.url()), page.content(), List.copyOf(requests));
        } finally {
            lock.unlock();
        }
    }
}
