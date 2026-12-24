package wiki.core.proposal;

import java.util.List;
import java.time.Instant;
import java.util.Objects;
import wiki.core.ids.AuditId;
import wiki.core.ids.WriteGrantId;
import wiki.core.model.Head;
import wiki.core.model.RevisionRef;

public record CommitReceipt(String receiptId, List<RevisionRef> writtenRevisions, List<Head> headsBefore, List<Head> headsAfter, long commitSeq, VerifiedProposalHash proposalHash, WriteGrantId grantId, AuditId auditId, Instant committedAt) {
    public CommitReceipt { if (receiptId == null || receiptId.isBlank() || commitSeq < 0) throw new IllegalArgumentException("invalid commit receipt"); writtenRevisions = List.copyOf(writtenRevisions); headsBefore = List.copyOf(headsBefore); headsAfter = List.copyOf(headsAfter); Objects.requireNonNull(proposalHash, "proposalHash"); Objects.requireNonNull(grantId, "grantId"); Objects.requireNonNull(auditId, "auditId"); Objects.requireNonNull(committedAt, "committedAt"); }
}
