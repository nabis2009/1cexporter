package com.onec.log.core.util;

/**
 * A wrapper for AutoCloseable resources that allows "releasing" ownership
 * to prevent automatic closing in try-with-resources.
 *
 * <p>This is useful when a resource is created and validated within a
 * try-with-resources block, but should be stored for later use if validation
 * succeeds. By calling {@link #release()}, the resource is transferred to
 * the caller, and the wrapper's {@link #close()} becomes a no-op.
 *
 * <p>Example usage:
 * <pre>{@code
 * try (var holder = new ReleasableResource<>(createClient())) {
 *     MyClient client = holder.get();
 *     if (client.ping()) {
 *         // Validation succeeded - release ownership
 *         this.client = holder.release();
 *         return true;
 *     }
 *     // Validation failed - client will be closed by try-with-resources
 * }
 * }</pre>
 *
 * <p><strong>Note:</strong> This class is NOT thread-safe and intended for
 * single-threaded local use only within a single method scope.
 *
 * @param <T> the type of the autocloseable resource
 */
public final class ReleasableResource<T extends AutoCloseable> implements AutoCloseable {

    private T resource;

    /**
     * Creates a new ReleasableResource wrapping the given resource.
     *
     * @param resource the resource to wrap (may be null)
     */
    public ReleasableResource(T resource) {
        this.resource = resource;
    }

    /**
     * Returns the wrapped resource.
     *
     * @return the resource, or null if already released
     */
    public T get() {
        return resource;
    }

    /**
     * Releases ownership of the resource, preventing {@link #close()} from closing it.
     *
     * <p>After calling this method:
     * <ul>
     *   <li>{@link #get()} will return null</li>
     *   <li>{@link #close()} will be a no-op</li>
     * </ul>
     *
     * @return the resource that was held
     */
    public T release() {
        T temp = resource;
        resource = null;
        return temp;
    }

    /**
     * Closes the resource if it has not been released.
     *
     * <p>If {@link #release()} was called before, this method does nothing.
     *
     * @throws Exception if closing the resource fails
     */
    @Override
    public void close() throws Exception {
        if (resource != null) {
            T temp = resource;
            resource = null;
            temp.close();
        }
    }
}
