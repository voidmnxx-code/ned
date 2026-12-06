package dev.ned.app;

/** Shell line that runs a workspace file, installing the needed Alpine package on first use. */
final class RunCommand {
    private RunCommand() {}

    private static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String need(String bin, String pkg) {
        return "{ command -v " + bin + " >/dev/null || apk add " + pkg + "; }";
    }

    /** @param path absolute path inside the guest, e.g. /workspace/app/main.py; null when the type is unknown */
    static String build(String path) {
        int slash = path.lastIndexOf('/');
        String dir = path.substring(0, slash);
        String file = path.substring(slash + 1);
        int dot = file.lastIndexOf('.');
        String ext = dot < 0 ? "" : file.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        String f = q(file);
        String run;
        switch (ext) {
            case "py": run = need("python3", "python3") + " && python3 " + f; break;
            case "sh": run = "sh " + f; break;
            case "js": run = need("node", "nodejs") + " && node " + f; break;
            case "rb": run = need("ruby", "ruby") + " && ruby " + f; break;
            case "lua": run = need("lua5.4", "lua5.4") + " && lua5.4 " + f; break;
            case "php": run = need("php83", "php83") + " && php83 " + f; break;
            case "go": run = need("go", "go") + " && go run " + f; break;
            case "java": run = need("java", "openjdk17") + " && java " + f; break;
            case "c": run = need("gcc", "gcc musl-dev") + " && gcc " + f + " -o /tmp/ned_out && /tmp/ned_out"; break;
            case "cpp": case "cc": run = need("g++", "g++ musl-dev") + " && g++ " + f + " -o /tmp/ned_out && /tmp/ned_out"; break;
            case "rs": run = need("rustc", "rust") + " && " + need("cc", "gcc musl-dev") + " && rustc " + f + " -o /tmp/ned_out && /tmp/ned_out"; break;
            default: return null;
        }
        return "clear; cd " + q(dir) + " && " + run;
    }
}
