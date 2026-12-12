package az.urlshortener.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/** Only the user who created a link may change or delete it; anonymous links have no owner. */
@ResponseStatus(HttpStatus.FORBIDDEN)
public class NotUrlOwnerException extends RuntimeException {

    public NotUrlOwnerException(String shortCode) {
        super("Only the owner can change '" + shortCode + "'");
    }
}
