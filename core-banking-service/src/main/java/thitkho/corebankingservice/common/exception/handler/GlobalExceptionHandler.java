package thitkho.corebankingservice.common.exception.handler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.TypeMismatchException;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.util.StringUtils;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import thitkho.corebankingservice.common.dto.FieldValidationError;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.common.web.ProblemDetailFactory;

import java.util.List;

@RestControllerAdvice
@RequiredArgsConstructor
@Slf4j
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    private final ProblemDetailFactory problemDetailFactory;

    @ExceptionHandler(BusinessException.class)
    public ProblemDetail handleBusinessException(BusinessException exception) {
        return problemDetailFactory.create(exception.getStatus(), exception.getErrorCode(), exception.getMessage(),
                "Business Rule Violation");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleIllegalArgument(IllegalArgumentException exception) {
        // Preserve Core's existing IllegalArgumentException response contract.
        ProblemDetail problemDetail = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, exception.getMessage());
        problemDetail.setTitle("Invalid Request Data");
        problemDetail.setProperty("errorCode", "INVALID_ARGUMENT");
        return problemDetail;
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problemDetail = problemDetailFactory.create(ErrorCode.VALIDATION_ERROR);
        problemDetail.setProperty("errors", exception.getBindingResult().getFieldErrors().stream()
                .map(error -> new FieldValidationError(error.getField(), String.valueOf(error.getDefaultMessage())))
                .toList());
        return handleExceptionInternal(exception, problemDetail, headers, HttpStatus.BAD_REQUEST, request);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problemDetail = problemDetailFactory.create(ErrorCode.VALIDATION_ERROR);
        List<FieldValidationError> errors = exception.getParameterValidationResults().stream()
                .flatMap(result -> {
                    String parameterField = resolveParameterField(result.getMethodParameter());
                    return result.getResolvableErrors().stream().map(error -> {
                        String field = error instanceof FieldError fieldError ? fieldError.getField() : parameterField;
                        return new FieldValidationError(field, String.valueOf(error.getDefaultMessage()));
                    });
                })
                .toList();
        problemDetail.setProperty("errors", errors);
        return handleExceptionInternal(exception, problemDetail, headers, HttpStatus.BAD_REQUEST, request);
    }

    @Override
    protected ResponseEntity<Object> handleServletRequestBindingException(ServletRequestBindingException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (exception instanceof MissingRequestHeaderException missingHeader) {
            ProblemDetail problemDetail = problemDetailFactory.create(ErrorCode.VALIDATION_ERROR);
            problemDetail.setProperty("errors", List.of(
                    new FieldValidationError(missingHeader.getHeaderName(), "Required header is missing")));
            return handleExceptionInternal(exception, problemDetail, headers, HttpStatus.BAD_REQUEST, request);
        }
        return handleExceptionInternal(exception, problemDetailFactory.create(ErrorCode.MALFORMED_REQUEST),
                headers, HttpStatus.BAD_REQUEST, request);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return handleExceptionInternal(exception, problemDetailFactory.create(ErrorCode.MALFORMED_REQUEST),
                headers, HttpStatus.BAD_REQUEST, request);
    }

    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return handleExceptionInternal(exception, problemDetailFactory.create(ErrorCode.MALFORMED_REQUEST),
                headers, HttpStatus.BAD_REQUEST, request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleDataIntegrityViolation(DataIntegrityViolationException exception) {
        return problemDetailFactory.create(ErrorCode.DATA_CONFLICT);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception exception) {
        log.error("Unhandled core-banking-service failure", exception);
        return problemDetailFactory.create(ErrorCode.INTERNAL_ERROR);
    }

    private String resolveParameterField(MethodParameter methodParameter) {
        RequestHeader requestHeader = methodParameter.getParameterAnnotation(RequestHeader.class);
        if (requestHeader != null) {
            if (StringUtils.hasText(requestHeader.name())) {
                return requestHeader.name();
            }
            if (StringUtils.hasText(requestHeader.value())) {
                return requestHeader.value();
            }
        }
        String parameterName = methodParameter.getParameterName();
        return parameterName != null ? parameterName : "parameter";
    }
}
