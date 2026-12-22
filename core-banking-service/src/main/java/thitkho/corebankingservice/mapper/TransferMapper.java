package thitkho.corebankingservice.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.ReportingPolicy;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.domain.transfer.TransferResult;

@Mapper(componentModel = "spring", unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface TransferMapper {
    TransferResponse toResponse(TransferResult transferResult);
}
