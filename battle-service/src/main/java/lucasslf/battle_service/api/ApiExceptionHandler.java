package lucasslf.battle_service.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** Safe error taxonomy (issue #99): typed 4xx messages pass,
 *  unexpected failures log traceback and return generic 500. */
@RestControllerAdvice
@lucasslf.battle_service.ApiRole
public class ApiExceptionHandler {
    private static final Logger log =
            LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
        HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
        if (status == null || status.is5xxServerError()) {
            log.error("request failed", e);
            return internal();
        }
        String reason = e.getReason() != null ? e.getReason()
                : status.getReasonPhrase();
        return ResponseEntity.status(status)
                .body(Map.of("error", reason, "code", "http_error"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> unexpected(Exception e) {
        log.error("unhandled error", e);
        return internal();
    }

    private ResponseEntity<Map<String, String>> internal() {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "internal server error",
                        "code", "internal_error"));
    }
}
