package wiki.http.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import wiki.http.application.ApiException;

@RestControllerAdvice
public final class ProblemAdvice {
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiDtos.ProblemResponse> api(ApiException failure, HttpServletRequest request) {
        return response(failure.status(), failure.code(), failure.getMessage(), failure.retryable(), request);
    }

    @ExceptionHandler({
        MissingRequestHeaderException.class,
        MissingServletRequestParameterException.class,
        MethodArgumentTypeMismatchException.class,
        HttpMessageNotReadableException.class,
        MethodArgumentNotValidException.class,
        IllegalArgumentException.class
    })
    ResponseEntity<ApiDtos.ProblemResponse> invalid(Exception failure, HttpServletRequest request) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", false, request);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    ResponseEntity<ApiDtos.ProblemResponse> missing(HttpServletRequest request) {
        ApiException failure = ApiException.notFound();
        return response(failure.status(), failure.code(), failure.getMessage(), failure.retryable(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiDtos.ProblemResponse> other(Exception failure, HttpServletRequest request) {
        return response(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_NOT_READY", "Service is not ready", true, request);
    }

    private ResponseEntity<ApiDtos.ProblemResponse> response(
            HttpStatus status,
            String code,
            String title,
            boolean retryable,
            HttpServletRequest request) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new ApiDtos.ProblemResponse(
                        "https://errors.shared-wiki.local/" + code.toLowerCase().replace('_', '-'),
                        title,
                        status.value(),
                        code,
                        retryable,
                        requestId(request),
                        Map.of()));
    }

    private static String requestId(HttpServletRequest request) {
        Object value = request.getAttribute(RequestContext.REQUEST_ID_ATTRIBUTE);
        return value == null ? null : value.toString();
    }
}
