package com.onec.log.exporter.spill;

/**
 * Time limits governing {@link FallbackEventLogWriter#close()}.
 *
 * <p>The two values are a pair rather than two parameters because they describe one thing: how long
 * the decorator's close is allowed to take. {@code drainTimeoutMs} is the ceiling the operator asked
 * for; {@code budgetMs} is the ceiling the exporter imposes on the whole close, and the drain gets
 * whatever is left of it once the replay service and the primary writer have had their turn.
 *
 * @param drainTimeoutMs upper bound on the in-flight drain, see {@code onec.log.spill.close-drain-timeout-ms};
 *                       {@code 0} disables the drain
 * @param budgetMs       the exporter's whole close budget, {@code max(1, graceful + force) * 1000}
 */
public record CloseBudget(long drainTimeoutMs, long budgetMs) {

    /**
     * Defaults for direct construction — tests and manual wiring outside Spring.
     *
     * <p>{@code 35_000} is the default {@code onec.log.shutdown.graceful-timeout-sec = 30} plus
     * {@code force-timeout-sec = 5} from {@code OnecLogShutdownProperties}. The number is duplicated
     * here deliberately: {@code onec-log-exporter} does not depend on the starter. The production
     * path always passes the real values through {@code SpillStorageFactoryDecorator}, so a future
     * change to the starter's defaults would only diverge for direct construction.
     */
    public static final CloseBudget DEFAULTS = new CloseBudget(2_000L, 35_000L);

    public CloseBudget {
        if (drainTimeoutMs < 0) {
            throw new IllegalArgumentException("drainTimeoutMs must be non-negative, got: " + drainTimeoutMs);
        }
        if (budgetMs < 0) {
            throw new IllegalArgumentException("budgetMs must be non-negative, got: " + budgetMs);
        }
    }
}
