package thitkho.corebankingservice.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.ReportingPolicy;
import thitkho.corebankingservice.common.dto.ledger.LedgerEntryResponse;
import thitkho.corebankingservice.common.dto.ledger.LedgerPostingResponse;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.PostedJournal;

@Mapper(componentModel = "spring", unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface LedgerMapper {
    @Mapping(target = "entries", source = "lines")
    LedgerPostingResponse toResponse(PostedJournal postedJournal);

    LedgerEntryResponse toResponse(LedgerLine ledgerLine);
}
