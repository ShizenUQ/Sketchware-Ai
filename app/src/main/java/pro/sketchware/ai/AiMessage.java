package pro.sketchware.ai;

public class AiMessage {
    public static final String USER = "user";
    public static final String ASSISTANT = "assistant";

    public String role;
    public String content;
    /** UI only: true while the reply is still streaming. Not saved. */
    public transient boolean streaming;
    /** UI only: reply failed, content holds the error. Not sent back to the AI. */
    public boolean error;

    public AiMessage() {
    }

    public AiMessage(String role, String content) {
        this.role = role;
        this.content = content;
    }

    public boolean isUser() {
        return USER.equals(role);
    }
}
