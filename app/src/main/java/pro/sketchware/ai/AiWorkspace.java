package pro.sketchware.ai;

import java.io.File;

/**
 * Where the AI's file tools read and write. The AI sees one virtual tree:
 * <pre>
 *   AndroidManifest.xml   (AI projects only)
 *   PROJECT.md            (the AI's own notes)
 *   java/                 Java sources
 *   res/                  Android resources
 *   assets/               raw assets
 * </pre>
 * Pure Java on purpose, so the tools can be tested off-device.
 */
public interface AiWorkspace {

    /** True for "AI Projects" (AI owns the whole source tree), false for block projects. */
    boolean isAiProject();

    /** Directory behind the virtual folder "java", "res" or "assets"; null if not available. */
    File dir(String top);

    /** File behind the virtual file "AndroidManifest.xml" or "PROJECT.md"; null if not available. */
    File topFile(String name);

    /** Where undo journals are kept. */
    File undoDir();

    /** Text of the last build's compile errors, or null if none saved. */
    String lastBuildLog();
}
