package wiki.http.application.port;

import wiki.core.port.SharedWikiProposalPort;
import wiki.core.proposal.Proposal;
import wiki.core.proposal.ProposalDiff;
import wiki.core.proposal.ProposalRequests;
import wiki.core.proposal.ValidationReport;
import wiki.core.proposal.WriteGrant;
import wiki.core.proposal.WriteGrantRevocationRequest;

/** S4 proposal boundary. Authentication is inherited from the S2 current-principal boundary. */
public interface SharedWikiS4Port extends SharedWikiS2Port {
    Proposal createProposal(CommandContext command, AuthorizedPrincipal principal, Proposal proposal);
    Proposal getProposal(AuthorizedPrincipal principal, String proposalId);
    ProposalDiff getProposalDiff(AuthorizedPrincipal principal, String proposalId);
    ValidationReport validateProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Validate request);
    Proposal submitProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Submit request);
    SharedWikiProposalPort.ApprovalResult approveProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Approve request);
    Proposal rejectProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Reject request);
    WriteGrant getWriteGrant(AuthorizedPrincipal principal, String proposalId);
    wiki.core.proposal.CommitReceipt commitProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Commit request);
    SharedWikiProposalPort.RebaseResult rebaseProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Rebase request);
    WriteGrant revokeWriteGrant(CommandContext command, AuthorizedPrincipal principal, WriteGrantRevocationRequest request);
}
