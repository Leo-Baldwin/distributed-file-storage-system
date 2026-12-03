package com.leo.dfss.cli;

import picocli.CommandLine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lets settings come from a file of {@code DFS_*=value} lines (as written by {@code dfs join},
 * and read by the systemd units too), so a joined machine can run {@code dfs backup ...} without
 * repeating flags. Precedence: command-line flags, then environment variables, then this file,
 * then built-in defaults.
 *
 * The file is {@code $DFS_CONFIG_FILE}, else {@code ~/.config/dfs/dfs.env}, else
 * {@code /etc/dfs/dfs.env}, whichever exists first. The system property {@code dfs.config.file}
 * overrides this ({@code none} disables it; tests use that).
 */
final class ConfigFileDefaults implements CommandLine.IDefaultValueProvider {

    private static final Pattern ENV_DEFAULT = Pattern.compile("\\$\\{env:(DFS_[A-Z0-9_]+)");

    private final Map<String, String> values;

    /** @throws IllegalStateException if a settings file was named explicitly but can't be read */
    ConfigFileDefaults() {
        Path file = locate();
        boolean explicit = System.getProperty("dfs.config.file") != null || System.getenv("DFS_CONFIG_FILE") != null;
        if (file != null && explicit && !Files.isReadable(file)) {
            // A service started with only DFS_CONFIG_FILE must not quietly run on built-in defaults
            throw new IllegalStateException("Settings file " + file + " (DFS_CONFIG_FILE) doesn't exist or can't be read");
        }
        this.values = file == null ? Map.of() : load(file);
    }

    static Path locate() {
        String prop = System.getProperty("dfs.config.file");
        if ("none".equals(prop)) return null;
        if (prop != null) return Path.of(prop);
        String env = System.getenv("DFS_CONFIG_FILE");
        if (env != null && !env.isBlank()) return Path.of(env);
        for (Path p : new Path[]{Path.of(System.getProperty("user.home"), ".config", "dfs", "dfs.env"),
                Path.of("/etc/dfs/dfs.env")}) {
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    /** Reads {@code KEY=value} lines; blank lines and {@code #} comments are skipped, quotes removed. */
    static Map<String, String> load(Path file) {
        Map<String, String> out = new HashMap<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String l = line.strip();
                int eq = l.indexOf('=');
                if (l.isEmpty() || l.startsWith("#") || eq <= 0) continue;
                String v = l.substring(eq + 1).strip();
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                    v = v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
                }
                out.put(l.substring(0, eq).strip(), v);
            }
        } catch (IOException e) {
            System.err.println("warning: couldn't read settings file " + file + ": " + e.getMessage());
        }
        return out;
    }

    @Override
    public String defaultValue(CommandLine.Model.ArgSpec arg) {
        // The default exactly as written in the annotation (picocli hands over an expanded one)
        String annotated = null;
        if (arg.userObject() instanceof java.lang.reflect.Field field) {
            CommandLine.Option option = field.getAnnotation(CommandLine.Option.class);
            if (option != null) annotated = option.defaultValue();
        }
        if (annotated == null) return null;
        Matcher m = ENV_DEFAULT.matcher(annotated);
        if (!m.find()) return null;
        String name = m.group(1);
        if (System.getenv(name) != null) return null; // the environment wins: use the annotated default
        return values.get(name); // null: the built-in default
    }
}
