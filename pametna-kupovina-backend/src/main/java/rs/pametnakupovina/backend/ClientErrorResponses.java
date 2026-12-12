package rs.pametnakupovina.backend;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Why a request was refused is written for the person using the app ("Za
 * veličinu pakovanja izaberi jedinicu"), so a client error carries it back
 * and the phone can show it next to the item. A server fault still says
 * nothing about its cause.
 */
@RestControllerAdvice
public class ClientErrorResponses {

    /** Shown when the database had no free connection in time (see busy). */
    public static final String BUSY_MESSAGE =
            "Server je trenutno preopterećen. Probaj ponovo za nekoliko sekundi.";
    public static final String BUSY_RETRY_AFTER_SECONDS = "5";

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> refused(
            ResponseStatusException exception
    ) {
        HttpStatusCode status = exception.getStatusCode();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status.value());

        if (status.is4xxClientError() && exception.getReason() != null) {
            body.put("message", exception.getReason());
        }
        if (exception instanceof FieldRefusal refusal) {
            body.put("field", refusal.getField());
        }

        return ResponseEntity.status(status)
                .headers(exception.getHeaders())
                .body(body);
    }

    /**
     * The pool gave no connection in time (hikari connection-timeout): the
     * server is overloaded, not broken, so the answer is 503 with a hint
     * when to come back instead of a bare 500.
     */
    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public ResponseEntity<Map<String, Object>> busy(RuntimeException exception) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", HttpStatus.SERVICE_UNAVAILABLE.value());
        body.put("message", BUSY_MESSAGE);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, BUSY_RETRY_AFTER_SECONDS)
                .body(body);
    }

    /**
     * A body that is not JSON, or a word where a number goes: Spring's own
     * answer was "Bad Request" in English with no message (temeljni test
     * 11.12.2026). The client shows this one.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException exception) {
        return refused(new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Zahtev nije ispravan: podaci nisu u očekivanom obliku. Proveri unete vrednosti."
        ));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> missing(MissingServletRequestParameterException exception) {
        return refused(new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Nedostaje podatak „" + exception.getParameterName() + "“."
        ));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> mismatched(MethodArgumentTypeMismatchException exception) {
        return refused(new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Podatak „" + exception.getName() + "“ nije ispravan."
        ));
    }

    /** Screenshot računa je mali; veći fajl ni ne stigne do čitanja. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> tooLarge(MaxUploadSizeExceededException exception) {
        return refused(new ResponseStatusException(
                HttpStatus.PAYLOAD_TOO_LARGE,
                "Fajl je prevelik. Pošalji screenshot računa ili PDF manji od 1 MB."
        ));
    }
}
