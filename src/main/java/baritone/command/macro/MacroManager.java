/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.command.macro;

import baritone.cache.CacheFiles;
import baritone.command.argument.CommandTokenizer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Persistent JSON-backed user command macro / alias registry supporting positional placeholders
 * ({@code $1}..{@code $9}, {@code $*}) and chained command bodies ({@code ;} / {@code &&}).
 */
public final class MacroManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<LinkedHashMap<String, String>>() {}.getType();

    private final Path file;
    private final Map<String, String> macros = new LinkedHashMap<>();

    public MacroManager(Path file) {
        this.file = file;
        load();
    }

    public synchronized void setMacro(String name, String body) {
        String key = normalize(name);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Macro name cannot be empty");
        }
        macros.put(key, body == null ? "" : body.trim());
        save();
    }

    public synchronized boolean removeMacro(String name) {
        String key = normalize(name);
        if (macros.remove(key) != null) {
            save();
            return true;
        }
        return false;
    }

    public synchronized String getMacro(String name) {
        return macros.get(normalize(name));
    }

    public synchronized boolean hasMacro(String name) {
        return macros.containsKey(normalize(name));
    }

    public synchronized Map<String, String> listMacros() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(macros));
    }

    public synchronized Set<String> getMacroNames() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(macros.keySet()));
    }

    /**
     * Expands {@code body} by substituting {@code $1}..{@code $9} with positional arguments and
     * {@code $*} with all arguments joined by spaces.
     */
    public static String expandBody(String body, List<String> args) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        String joinedRaw = args == null || args.isEmpty() ? "" : String.join(" ", args);
        StringBuilder joinedQuotedBuilder = new StringBuilder();
        if (args != null) {
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    joinedQuotedBuilder.append(' ');
                }
                joinedQuotedBuilder.append(CommandTokenizer.quoteIfNeeded(args.get(i)));
            }
        }
        String joinedQuoted = joinedQuotedBuilder.toString();

        StringBuilder out = new StringBuilder(body.length() + joinedQuoted.length());
        int len = body.length();
        char quote = 0;
        for (int i = 0; i < len; i++) {
            char c = body.charAt(i);
            if (quote == 0 && (c == '"' || c == '\'')) {
                quote = c;
                out.append(c);
                continue;
            } else if (quote != 0 && c == quote) {
                quote = 0;
                out.append(c);
                continue;
            } else if (c == '\\' && i + 1 < len && quote != '\'') {
                out.append(c).append(body.charAt(i + 1));
                i++;
                continue;
            }
            if (c == '$' && i + 1 < len) {
                char next = body.charAt(i + 1);
                if (next == '*') {
                    out.append(quote == 0 ? joinedQuoted : escapeInsideDoubleQuotes(joinedRaw, quote));
                    i++;
                    continue;
                }
                if (next >= '1' && next <= '9') {
                    int idx = next - '1';
                    if (args != null && idx < args.size()) {
                        String val = args.get(idx);
                        out.append(quote == 0 ? CommandTokenizer.quoteIfNeeded(val) : escapeInsideDoubleQuotes(val, quote));
                    }
                    i++;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString().trim();
    }

    private static String escapeInsideDoubleQuotes(String s, char quote) {
        if (s == null) {
            return "";
        }
        if (quote == '"') {
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
        return s;
    }

    public synchronized void load() {
        macros.clear();
        if (file == null || !Files.exists(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, String> loaded = GSON.fromJson(reader, MAP_TYPE);
            if (loaded != null) {
                for (Map.Entry<String, String> e : loaded.entrySet()) {
                    String k = normalize(e.getKey());
                    if (!k.isEmpty() && e.getValue() != null) {
                        macros.put(k, e.getValue());
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized void save() {
        if (file == null) {
            return;
        }
        try {
            Path parent = file.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(macros, MAP_TYPE, writer);
            }
            CacheFiles.moveIntoPlace(tmp, file);
        } catch (IOException ignored) {
        }
    }

    private static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.US);
    }
}
