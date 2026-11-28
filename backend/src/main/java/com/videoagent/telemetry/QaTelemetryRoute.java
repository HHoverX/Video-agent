package com.videoagent.telemetry;

/** Bounded QA routes used by logs and low-cardinality metric tags. */
public enum QaTelemetryRoute {
    AGENTIC("agentic");

    private final String value;

    QaTelemetryRoute(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
