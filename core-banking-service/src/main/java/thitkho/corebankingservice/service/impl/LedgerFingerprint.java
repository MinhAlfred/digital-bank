package thitkho.corebankingservice.service.impl;

import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.LedgerPosting;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class LedgerFingerprint {
    private LedgerFingerprint() {
    }

    static String of(LedgerPosting ledgerPosting) {
        MessageDigest messageDigest = digest();
        field(messageDigest, LedgerConstants.FINGERPRINT_VERSION);
        field(messageDigest, ledgerPosting.currency());
        field(messageDigest, ledgerPosting.reason());
        field(messageDigest, Integer.toString(ledgerPosting.lines().size()));
        for (LedgerLine ledgerLine : ledgerPosting.lines()) {
            field(messageDigest, ledgerLine.accountId().toString());
            field(messageDigest, ledgerLine.side().name());
            field(messageDigest, ledgerLine.amount().toPlainString());
        }
        return HexFormat.of().formatHex(messageDigest.digest());
    }

    static long lockKey(String actorId, String idempotencyKey) {
        MessageDigest messageDigest = digest();
        field(messageDigest, actorId);
        field(messageDigest, LedgerConstants.POSTING_OPERATION);
        field(messageDigest, idempotencyKey);
        return ByteBuffer.wrap(messageDigest.digest()).getLong();
    }

    private static void field(MessageDigest messageDigest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        messageDigest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        messageDigest.update(bytes);
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Required SHA-256 algorithm unavailable", exception);
        }
    }
}
