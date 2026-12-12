package az.urlshortener.exception;

/** Redis failed or its circuit breaker is open. Internal: callers fall back to Cassandra, it never reaches a client. */
public class CacheUnavailableException extends RuntimeException {

    public CacheUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
