package com.flowgate.core.model;

/** Why a rate-limit check came out the way it did. */
public enum Outcome {

    /** Within the limit. */
    ALLOWED("allowed"),

    /** Let through without being counted, because Redis was unreachable and the policy is FAIL_OPEN. */
    FAILED_OPEN("fail_open"),

    /** Over the limit for now, or Redis was unreachable and the policy is FAIL_CLOSED. Worth retrying. */
    DENIED("denied"),

    /** Asked for more units than the rule can ever hold. No amount of waiting helps. */
    EXCEEDS_CAPACITY("denied");

    private final String metricTag;

    Outcome(String metricTag) {
        this.metricTag = metricTag;
    }

    /** Value of the {@code outcome} tag on the {@code flowgate.requests} metric. */
    public String metricTag() {
        return metricTag;
    }
}
