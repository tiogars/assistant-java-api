package fr.tiogars.domaintemplate.domains.assistant;

/** A safe domain rejection, with no reference to objects in inaccessible workspaces. */
public final class AssistantProblem extends RuntimeException {
    private final int status;
    private final String code;

    public AssistantProblem(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
