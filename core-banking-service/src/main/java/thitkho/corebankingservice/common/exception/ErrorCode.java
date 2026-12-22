package thitkho.corebankingservice.common.exception;

import org.springframework.http.HttpStatus;

/** Stable business error codes and their existing HTTP mappings. */
public enum ErrorCode {
    ACCOUNT_NOT_FOUND("ANF01", HttpStatus.NOT_FOUND, "Account not found"),
    CUSTOMER_NOT_ELIGIBLE("CNE01", HttpStatus.CONFLICT, "Customer is not active"),
    UNSUPPORTED_CURRENCY("UC01", HttpStatus.BAD_REQUEST, "Unsupported currency"),
    UNAUTHENTICATED("UA01", HttpStatus.UNAUTHORIZED, "Authentication required"),
    ACCESS_DENIED("AD01", HttpStatus.FORBIDDEN, "Access denied"),
    UPSTREAM_TIMEOUT("UT01", HttpStatus.GATEWAY_TIMEOUT, "Customer service timed out"),
    CUSTOMER_SERVICE_UNAVAILABLE("CSU01", HttpStatus.SERVICE_UNAVAILABLE, "Customer service is unavailable"),
    INVALID_CUSTOMER_RESPONSE("ICR01", HttpStatus.BAD_GATEWAY, "Invalid customer service response"),
    VALIDATION_ERROR("VE01", HttpStatus.BAD_REQUEST, "Validation failed"),
    MALFORMED_REQUEST("MR01", HttpStatus.BAD_REQUEST, "Malformed request"),
    DATA_CONFLICT("DC01", HttpStatus.CONFLICT, "The request conflicts with existing data"),
    INVALID_LEDGER_POSTING("ILP01", HttpStatus.BAD_REQUEST, "Invalid ledger posting"),
    UNBALANCED_LEDGER_POSTING("ULP01", HttpStatus.BAD_REQUEST, "Ledger debits and credits must balance"),
    LEDGER_CURRENCY_MISMATCH("LCM01", HttpStatus.CONFLICT, "Ledger account currency does not match"),
    LEDGER_ACCOUNT_NOT_ACTIVE("LANA01", HttpStatus.CONFLICT, "Ledger account is not active"),
    INSUFFICIENT_FUNDS("IF01", HttpStatus.CONFLICT, "Insufficient funds"),
    LEDGER_BALANCE_OVERFLOW("LBO01", HttpStatus.CONFLICT, "Ledger balance is outside the supported range"),
    IDEMPOTENCY_CONFLICT("IC01", HttpStatus.CONFLICT, "Idempotency key was used for a different request"),
    SAME_ACCOUNT_TRANSFER("SAT01", HttpStatus.BAD_REQUEST, "Source and destination accounts must be different"),
    INVALID_TRANSFER_AMOUNT("ITA01", HttpStatus.BAD_REQUEST, "Invalid transfer amount"),
    INTERNAL_ERROR("IE01", HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred");

    private final String code;
    private final HttpStatus status;
    private final String message;

    ErrorCode(String code, HttpStatus status, String message) {
        this.code = code;
        this.status = status;
        this.message = message;
    }

    public String getCode() {
        return code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }
}
