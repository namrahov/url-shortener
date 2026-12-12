package az.urlshortener.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.BAD_REQUEST)
public class InvalidLongUrlException extends RuntimeException {

    public InvalidLongUrlException(String message) {
        super(message);
    }
}
