package com.cya;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** A refused start because another command holds {@link NetworkLock} is a message, not a stack trace. */
public class NetworkLockFailureAnalyzer extends AbstractFailureAnalyzer<NetworkLock.Held> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, NetworkLock.Held cause) {
        return new FailureAnalysis(cause.getMessage(),
                "Wait for that command to finish, or stop it, then retry. Running it alongside would add the two"
                        + " commands' requests to the same hosts.", cause);
    }
}
