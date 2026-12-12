package pro.sketchware.ai;

import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Cheap checks run on every file the AI writes. They catch the usual AI slips
 * (cut-off output, wrong class name, broken XML) before the user waits for a build.
 */
public final class AiLint {

    private static final Pattern PUBLIC_TYPE = Pattern.compile(
            "(?m)^\\s*public\\s+(?:(?:final|abstract|static|sealed)\\s+)*(?:class|interface|enum|@interface|record)\\s+(\\w+)");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");

    private AiLint() {
    }

    /** @param virtualPath e.g. java/com/x/Main.java */
    public static List<String> check(String virtualPath, String content) {
        List<String> warnings = new ArrayList<>();
        String lower = virtualPath.toLowerCase();
        if (lower.endsWith(".java")) {
            checkJava(virtualPath, content, warnings);
        } else if (lower.endsWith(".kt")) {
            String balance = braceBalance(content);
            if (balance != null) warnings.add(balance);
        } else if (lower.endsWith(".xml")) {
            String xml = xmlProblem(content);
            if (xml != null) warnings.add(xml);
        }
        return warnings;
    }

    private static void checkJava(String path, String content, List<String> out) {
        String balance = braceBalance(content);
        if (balance != null) out.add(balance);

        String fileName = path.substring(path.lastIndexOf('/') + 1);
        String base = fileName.substring(0, fileName.length() - ".java".length());
        Matcher m = PUBLIC_TYPE.matcher(content);
        if (m.find() && !m.group(1).equals(base)) {
            out.add("public type '" + m.group(1) + "' must be in a file named " + m.group(1)
                    + ".java, but this file is " + fileName + " (compile error).");
        }

        if (path.startsWith("java/")) {
            int slash = path.lastIndexOf('/');
            String folder = slash > "java/".length() ? path.substring("java/".length(), slash).replace('/', '.') : "";
            Matcher pm = PACKAGE.matcher(content);
            String declared = pm.find() ? pm.group(1) : "";
            if (!declared.equals(folder)) {
                out.add("package line says '" + declared + "' but the folder is '" + folder
                        + "'. They should match (move the file or fix the package line).");
            }
        }
    }

    /**
     * Counts braces/parens outside strings and comments.
     *
     * @return a warning, or null if balanced
     */
    static String braceBalance(String s) {
        int curly = 0, paren = 0, square = 0;
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else if (c == '"' && s.startsWith("\"\"\"", i)) {
                int end = s.indexOf("\"\"\"", i + 3);
                i = end < 0 ? n : end + 3;
            } else if (c == '"' || c == '\'') {
                char q = c;
                i++;
                while (i < n && s.charAt(i) != q && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\') i++;
                    i++;
                }
                i++;
            } else {
                if (c == '{') curly++;
                else if (c == '}') curly--;
                else if (c == '(') paren++;
                else if (c == ')') paren--;
                else if (c == '[') square++;
                else if (c == ']') square--;
                i++;
            }
        }
        if (curly == 0 && paren == 0 && square == 0) return null;
        StringBuilder sb = new StringBuilder("brackets are not balanced (");
        if (curly != 0) sb.append(Math.abs(curly)).append(curly > 0 ? " unclosed {" : " extra }");
        if (paren != 0) sb.append(curly != 0 ? ", " : "").append(Math.abs(paren)).append(paren > 0 ? " unclosed (" : " extra )");
        if (square != 0) sb.append(curly != 0 || paren != 0 ? ", " : "").append(Math.abs(square)).append(square > 0 ? " unclosed [" : " extra ]");
        sb.append("). The file may be cut off or have a typo.");
        return sb.toString();
    }

    /** @return null if the XML is well-formed, else a short description */
    static String xmlProblem(String content) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(false);
            DocumentBuilder b = f.newDocumentBuilder();
            b.setErrorHandler(null);
            b.parse(new InputSource(new StringReader(content)));
            return null;
        } catch (SAXParseException e) {
            return "XML is not well-formed at line " + e.getLineNumber() + ": " + e.getMessage();
        } catch (Exception e) {
            String msg = e.getMessage();
            return "XML is not well-formed: " + (msg == null ? e.getClass().getSimpleName() : msg);
        }
    }
}
