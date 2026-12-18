package cloud.dashaun.advisor.repository;

import java.nio.file.Path;

import cloud.dashaun.advisor.repository.Fleet.Workspace;

public record TrackedChange(String branch, String head, String baseBranch, String originalBase, boolean opened) {

    public static Path file(Workspace workspace) {
        return workspace.state().resolve("proposal.json");
    }

    public boolean matches(ForgeApi.Proposal proposal) {
        return branch.equals(proposal.branch()) && head.equals(proposal.head()) && baseBranch.equals(proposal.base());
    }

}
