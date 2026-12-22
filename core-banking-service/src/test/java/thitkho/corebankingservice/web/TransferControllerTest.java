package thitkho.corebankingservice.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import thitkho.corebankingservice.common.constant.TransferApiConstants;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.common.exception.handler.GlobalExceptionHandler;
import thitkho.corebankingservice.common.web.ProblemDetailFactory;
import thitkho.corebankingservice.config.ApplicationConfiguration;
import thitkho.corebankingservice.config.SecurityConfig;
import thitkho.corebankingservice.domain.transfer.TransferStatus;
import thitkho.corebankingservice.security.handler.SecurityProblemHandler;
import thitkho.corebankingservice.service.TransferService;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

@WebMvcTest(TransferController.class)
@ActiveProfiles("test")
@Import({SecurityConfig.class, ApplicationConfiguration.class, ProblemDetailFactory.class, GlobalExceptionHandler.class,
        SecurityProblemHandler.class})
class TransferControllerTest {
    private final UUID transferId = UUID.fromString("30000000-0000-0000-0000-000000000001");
    private final UUID fromAccountId = UUID.fromString("20000000-0000-0000-0000-000000000001");
    private final UUID toAccountId = UUID.fromString("20000000-0000-0000-0000-000000000002");
    private final String accessToken = "test-access-token";
    private final String idempotencyKey = "transfer-key-001";
    private final Instant now = Instant.parse("2026-11-24T03:00:00Z");
    private final TransferResponse transferResponse = new TransferResponse(transferId, fromAccountId, toAccountId,
            "100000", "VND", "Rent payment", TransferStatus.COMPLETED, now);

    @Autowired private MockMvcTester mockMvcTester;
    @Autowired private JsonMapper jsonMapper;
    @MockitoBean private TransferService transferService;
    @MockitoBean private JwtDecoder jwtDecoder;

    @Test
    void create_validRequest_usesVerifiedTokenAndHeaderAndReturnsCreated() throws Exception {
        CreateTransferRequest expectedRequest = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("100000"), "VND", "Rent payment");
        given(transferService.transfer(idempotencyKey, expectedRequest, accessToken)).willReturn(transferResponse);

        MvcTestResult result = mockMvcTester.post().uri(TransferApiConstants.BASE_PATH)
                .with(jwt().jwt(builder -> builder.tokenValue(accessToken).subject("provider|opaque-subject")))
                .header(TransferApiConstants.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                .header("X-User-Id", "forged-owner")
                .contentType(MediaType.APPLICATION_JSON)
                .content(validPayload("\"100000\""))
                .exchange();

        assertThat(result).hasStatus(201);
        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(body(result)).containsOnlyKeys("id", "fromAccountId", "toAccountId", "amount", "currency",
                        "description", "status", "createdAt")
                .containsEntry("id", transferId.toString())
                .containsEntry("fromAccountId", fromAccountId.toString())
                .containsEntry("toAccountId", toAccountId.toString())
                .containsEntry("amount", "100000")
                .containsEntry("currency", "VND")
                .containsEntry("description", "Rent payment")
                .containsEntry("status", "COMPLETED")
                .containsEntry("createdAt", now.toString());
        then(transferService).should().transfer(idempotencyKey, expectedRequest, accessToken);
    }

    @Test
    void create_numericAmount_deserializesToBigDecimal() throws Exception {
        CreateTransferRequest expectedRequest = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("12.34"), "USD", "Rent payment");
        TransferResponse usdResponse = new TransferResponse(transferId, fromAccountId, toAccountId,
                "12.34", "USD", "Rent payment", TransferStatus.COMPLETED, now);
        given(transferService.transfer(idempotencyKey, expectedRequest, accessToken)).willReturn(usdResponse);

        MvcTestResult result = post(idempotencyKey,
                """
                {"fromAccountId":"%s","toAccountId":"%s","amount":12.34,"currency":"USD","description":"Rent payment"}
                """.formatted(fromAccountId, toAccountId));

        assertThat(result).hasStatus(201);
        assertThat(body(result)).containsEntry("amount", "12.34").containsEntry("currency", "USD");
    }

    @Test
    void create_missingIdempotencyKeyHeader_returnsValidationErrorWithoutCallingService() throws Exception {
        MvcTestResult result = mockMvcTester.post().uri(TransferApiConstants.BASE_PATH)
                .with(jwt().jwt(builder -> builder.tokenValue(accessToken).subject("provider|opaque-subject")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(validPayload("\"100000\""))
                .exchange();

        assertError(result, 400, "VALIDATION_ERROR");
        assertThat(errors(result)).anySatisfy(error -> assertThat(error.get("field")).isEqualTo("Idempotency-Key"));
        then(transferService).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void create_blankOrOversizedIdempotencyKeyHeader_returnsValidationError(String headerValue) throws Exception {
        assertInvalidHeader(headerValue);
        assertInvalidHeader("k".repeat(129));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"fromAccountId\":null,\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":100,\"currency\":\"VND\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":null,\"amount\":100,\"currency\":\"VND\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":0,\"currency\":\"VND\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":-100,\"currency\":\"VND\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":100,\"currency\":\"vnd\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":100,\"currency\":\"VND\",\"description\":\"   \"}"
    })
    void create_invalidFields_returnsValidationErrorWithoutCallingService(String payload) throws Exception {
        MvcTestResult result = post(idempotencyKey, payload);

        assertError(result, 400, "VALIDATION_ERROR");
        assertThat(body(result)).containsKey("errors");
        assertThat(result.getResponse().getContentAsString()).doesNotContain("rejectedValue");
        then(transferService).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "customerId", "status", "createdAt", "version", "idempotencyKey", "unknown"})
    void create_serverOwnedOrUnknownField_rejectsRequest(String field) throws Exception {
        String payload = """
                {"fromAccountId":"%s","toAccountId":"%s","amount":100,"currency":"VND","description":"Test","%s":"forged"}
                """.formatted(fromAccountId, toAccountId, field);

        assertError(post(idempotencyKey, payload), 400, "MALFORMED_REQUEST");
        then(transferService).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{",
            "[]",
            "{\"fromAccountId\":\"not-a-uuid\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":100,\"currency\":\"VND\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":\"abc\",\"currency\":\"VND\",\"description\":\"Test\"}",
            "{\"fromAccountId\":\"20000000-0000-0000-0000-000000000001\",\"toAccountId\":\"20000000-0000-0000-0000-000000000002\",\"amount\":100,\"currency\":123,\"description\":\"Test\"}"
    })
    void create_malformedBodyOrWrongTypes_returnsSafeProblem(String payload) throws Exception {
        assertError(post(idempotencyKey, payload), 400, "MALFORMED_REQUEST");
        then(transferService).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"ACCOUNT_NOT_FOUND", "CUSTOMER_NOT_ELIGIBLE", "UNSUPPORTED_CURRENCY",
            "SAME_ACCOUNT_TRANSFER", "INVALID_TRANSFER_AMOUNT", "LEDGER_CURRENCY_MISMATCH",
            "LEDGER_ACCOUNT_NOT_ACTIVE", "INSUFFICIENT_FUNDS", "LEDGER_BALANCE_OVERFLOW", "IDEMPOTENCY_CONFLICT",
            "UPSTREAM_TIMEOUT", "CUSTOMER_SERVICE_UNAVAILABLE", "INVALID_CUSTOMER_RESPONSE"})
    void create_serviceFailure_preservesBusinessContract(ErrorCode errorCode) throws Exception {
        CreateTransferRequest expectedRequest = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("100000"), "VND", "Rent payment");
        given(transferService.transfer(idempotencyKey, expectedRequest, accessToken))
                .willThrow(new BusinessException(errorCode));

        assertError(post(idempotencyKey, validPayload("\"100000\"")), errorCode.getStatus().value(), errorCode.name());
    }

    @Test
    void create_missingToken_rejectsEvenWithForgedIdentityHeaders() throws Exception {
        MvcTestResult result = mockMvcTester.post().uri(TransferApiConstants.BASE_PATH)
                .header(TransferApiConstants.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                .header("X-User-Id", fromAccountId.toString())
                .header("X-Internal-Secret", "forged")
                .contentType(MediaType.APPLICATION_JSON)
                .content(validPayload("\"100000\""))
                .exchange();

        assertError(result, 401, "UNAUTHENTICATED");
        assertThat(result.getResponse().getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        then(transferService).shouldHaveNoInteractions();
    }

    @Test
    void create_invalidToken_rejectsBeforeService() throws Exception {
        given(jwtDecoder.decode("invalid-token")).willThrow(new BadJwtException("Invalid token"));

        MvcTestResult result = mockMvcTester.post().uri(TransferApiConstants.BASE_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer invalid-token")
                .header(TransferApiConstants.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(validPayload("\"100000\""))
                .exchange();

        assertError(result, 401, "UNAUTHENTICATED");
        then(transferService).shouldHaveNoInteractions();
    }

    private void assertInvalidHeader(String headerValue) throws Exception {
        MvcTestResult result = post(headerValue, validPayload("\"100000\""));
        assertError(result, 400, "VALIDATION_ERROR");
        assertThat(errors(result)).anySatisfy(error -> assertThat(error.get("field")).isEqualTo("Idempotency-Key"));
        assertThat(result.getResponse().getContentAsString()).doesNotContain("rejectedValue");
        then(transferService).shouldHaveNoInteractions();
    }

    private MvcTestResult post(String headerValue, String body) {
        return mockMvcTester.post().uri(TransferApiConstants.BASE_PATH)
                .with(jwt().jwt(builder -> builder.tokenValue(accessToken).subject("provider|opaque-subject")))
                .header(TransferApiConstants.IDEMPOTENCY_KEY_HEADER, headerValue)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private String validPayload(String amountLiteral) {
        return """
                {"fromAccountId":"%s","toAccountId":"%s","amount":%s,"currency":"VND","description":"Rent payment"}
                """.formatted(fromAccountId, toAccountId, amountLiteral);
    }

    private Map<String, Object> body(MvcTestResult result) throws Exception {
        return jsonMapper.readValue(result.getResponse().getContentAsString(), new TypeReference<>() { });
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> errors(MvcTestResult result) throws Exception {
        return (List<Map<String, Object>>) body(result).get("errors");
    }

    private void assertError(MvcTestResult result, int status, String errorCode) throws Exception {
        assertThat(result).hasStatus(status);
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        assertThat(body(result)).containsEntry("errorCode", errorCode).containsEntry("status", status)
                .containsKey("timestamp");
    }
}
