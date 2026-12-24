package wiki.core.port;

import wiki.core.ids.ProposalId;
import wiki.core.proposal.ApprovalRecord;
import wiki.core.proposal.CommitReceipt;
import wiki.core.proposal.Proposal;
import wiki.core.proposal.ProposalDiff;
import wiki.core.proposal.ProposalRequests;
import wiki.core.proposal.ValidationReport;
import wiki.core.proposal.WriteGrant;
import wiki.core.proposal.WriteGrantRevocationRequest;

public interface SharedWikiProposalPort {
    Proposal createProposal(Proposal proposal);
    Proposal getProposal(ProposalId proposalId);
    ProposalDiff getProposalDiff(ProposalId proposalId);
    ValidationReport validateProposal(ProposalRequests.Validate request);
    Proposal submitProposal(ProposalRequests.Submit request);
    ApprovalResult approveProposal(ProposalRequests.Approve request);
    Proposal rejectProposal(ProposalRequests.Reject request);
    WriteGrant getWriteGrant(ProposalId proposalId);
    CommitReceipt commitProposal(ProposalRequests.Commit request);
    RebaseResult rebaseProposal(ProposalRequests.Rebase request);
    WriteGrant revokeWriteGrant(WriteGrantRevocationRequest request);

    record ApprovalResult(Proposal proposal, ApprovalRecord approval, WriteGrant writeGrant) { }
    record RebaseResult(Proposal proposal, wiki.core.proposal.VerifiedProposalHash previousProposalHash) { }
}
