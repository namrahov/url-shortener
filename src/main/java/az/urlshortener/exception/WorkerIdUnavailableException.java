package az.urlshortener.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/**
 * This instance holds no valid worker id lease right now (Redis unreachable, lease lost, or still waiting for the
 * previous owner's timestamp range to pass), so it must not generate ids. Redirects are unaffected.
 */
@ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
public class WorkerIdUnavailableException extends RuntimeException {

    public WorkerIdUnavailableException(String message) {
        super(message);
    }
}
