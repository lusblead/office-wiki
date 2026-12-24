package wiki.core.proposal;

import java.util.List;
import java.util.Objects;

/** Validation is valid exactly when it has no ERROR finding for the submitted proposal hash. */
public record ValidationReport(VerifiedProposalHash proposalHash, List<ValidationIssue> issues) {
    public ValidationReport {
        Objects.requireNonNull(proposalHash, "proposalHash");
        issues = List.copyOf(Objects.requireNonNull(issues, "issues"));
    }

    public boolean valid() {
        return issues.stream().noneMatch(issue -> issue.severity() == ValidationIssue.Severity.ERROR);
    }
}
