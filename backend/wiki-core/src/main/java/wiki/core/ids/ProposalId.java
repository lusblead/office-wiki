package wiki.core.ids;

public record ProposalId(String value) {
    public ProposalId { value = AgentAppId.requireOpaque(value, "proposalId"); }
}
