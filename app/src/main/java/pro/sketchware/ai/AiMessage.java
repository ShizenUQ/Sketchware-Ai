package pro.sketchware.ai;

public class AiMessage {
    public static final String USER = "user";
    public static final String ASSISTANT = "assistant";

    public String role;
    public String content;
    /** UI only: true while the reply is still streaming. Not saved. */
    public transient boolean streaming;
    /** UI only: the model's visible reasoning (tail), shown in a collapsible box. Not saved. */
    public transient String thinking;
    /** UI only: total length of the reasoning so far. */
    public transient int thinkingChars;
    /** UI only: the thinking box is expanded. */
    public transient boolean thinkingOpen;
    /** UI only: reply failed, content holds the error. Not sent back to the AI. */
    public boolean error;
    /** null = normal chat message. Others: "tool_result" (IDE feedback to the AI), "changes" (file list + Undo), "notice". */
    public String kind;
    /** For kind "changes": id of the undo journal. */
    public String undoId;
    /** For kind "tool_result": short line shown in the chat instead of the full result. */
    public String summary;
    /** For kind "changes": the user already undid it. */
    public boolean undone;

    public static final String KIND_TOOL_RESULT = "tool_result";
    public static final String KIND_CHANGES = "changes";
    public static final String KIND_NOTICE = "notice";

    /** True for messages that are shown in the chat but never sent to the AI. */
    public boolean isLocalOnly() {
        return KIND_CHANGES.equals(kind) || KIND_NOTICE.equals(kind);
    }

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
