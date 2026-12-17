package net.domcraft.dombetaticket.storage;

import java.time.LocalDateTime;
import java.util.UUID;

/** テーブルの全列。codeHash は表示・ログへ渡さないこと。 */
public record TicketRow(UUID serial, String label, String status, boolean materialized, String codeHash,
                        UUID claimedByUuid, String claimedByName, LocalDateTime claimedAt,
                        UUID redeemedByUuid, String redeemedByName, LocalDateTime redeemedAt,
                        String redeemedServer, UUID lastHolderUuid, LocalDateTime lastSeenAt,
                        String issuedBy, LocalDateTime issuedAt) {}
