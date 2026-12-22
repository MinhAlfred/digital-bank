package thitkho.corebankingservice.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import thitkho.corebankingservice.common.constant.TransferApiConstants;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.service.TransferService;

@RestController
@RequestMapping(TransferApiConstants.BASE_PATH)
class TransferController {
    private final TransferService transferService;

    TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    @Operation(summary = "Transfer funds between customer accounts")
    @ApiResponse(responseCode = "201", description = "Transfer completed", useReturnTypeSchema = true)
    ResponseEntity<TransferResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = TransferApiConstants.IDEMPOTENCY_KEY_HEADER)
            @NotBlank @Size(max = TransferApiConstants.MAX_IDEMPOTENCY_KEY_LENGTH) String idempotencyKey,
            @Valid @RequestBody CreateTransferRequest request) {
        TransferResponse transferResponse = transferService.transfer(idempotencyKey, request, jwt.getTokenValue());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(transferResponse);
    }
}
