package dev.aiops.showcase.api;

import dev.aiops.showcase.llm.ModelUnavailableException;
import dev.aiops.showcase.llm.StructuredOutput;
import dev.aiops.showcase.security.injection.PromptBlockedException;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps domain errors to RFC 9457 problem details. */
@RestControllerAdvice
public class ApiErrorHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiErrorHandler.class);

    /**
     * Blocked prompt.
     *
     * @param e cause
     * @return 422
     */
    @ExceptionHandler
    ProblemDetail blocked(PromptBlockedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, e.getMessage());
    }

    /**
     * Missing data, or data of another tenant.
     *
     * @param e cause
     * @return 404
     */
    @ExceptionHandler
    ProblemDetail missing(NoSuchElementException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    /**
     * Wrong state.
     *
     * @param e cause
     * @return 409
     */
    @ExceptionHandler
    ProblemDetail conflict(IllegalStateException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    /**
     * Missing right.
     *
     * @param e cause
     * @return 403
     */
    @ExceptionHandler
    ProblemDetail denied(AccessDeniedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, e.getMessage());
    }

    /**
     * Unusable model answer.
     *
     * @param e cause
     * @return 502
     */
    @ExceptionHandler
    ProblemDetail badModel(StructuredOutput.InvalidModelOutputException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, e.getMessage());
    }

    /**
     * Provider not reachable, wrong key, timeout. Details go to the log only.
     *
     * @param e cause
     * @return 503
     */
    @ExceptionHandler
    ProblemDetail provider(ModelUnavailableException e) {
        LOG.warn("Model provider failed", e);
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
    }
}
