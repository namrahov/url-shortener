package az.urlshortener.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/** Another change got in between our read and our conditional write ({@code IF version = ?} failed). Retry. */
@ResponseStatus(HttpStatus.CONFLICT)
public class ConcurrentUrlChangeException extends RuntimeException {

    public ConcurrentUrlChangeException(String shortCode) {
        super("'" + shortCode + "' was changed concurrently; read it again and retry");
    }
}
