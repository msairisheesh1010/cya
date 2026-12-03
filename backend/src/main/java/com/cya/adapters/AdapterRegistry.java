package com.cya.adapters;

import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Looks up the adapter for a source type. Every {@link JobSourceAdapter} bean is registered automatically. */
@Component
public class AdapterRegistry {

    private final Map<SourceType, JobSourceAdapter> byType = new EnumMap<>(SourceType.class);

    public AdapterRegistry(List<JobSourceAdapter> adapters) {
        for (var a : adapters) {
            var previous = byType.put(a.type(), a);
            if (previous != null) {
                throw new IllegalStateException("Two adapters for " + a.type() + ": "
                        + previous.getClass().getName() + " and " + a.getClass().getName());
            }
        }
    }

    public Optional<JobSourceAdapter> find(SourceType type) {
        return Optional.ofNullable(byType.get(type));
    }

    public java.util.Collection<JobSourceAdapter> all() {
        return java.util.Collections.unmodifiableCollection(byType.values());
    }
}
