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

package baritone.command.argument;

import java.util.ArrayList;
import java.util.List;

/**
 * Shell-style tokenizer and command-chain splitter for CLI 2.0.
 * <p>
 * Supports double-quoted ({@code "..."}), single-quoted ({@code '...'}), and backslash-escaped
 * tokens while preserving exact character offsets and {@code rawRest} slices, plus top-level
 * unquoted {@code ;} and {@code &&} command chaining.
 */
public final class CommandTokenizer {

    public enum ChainOp {
        START,
        ALWAYS, // ;
        AND     // &&
    }

    public static final class Token {
        public final String value;
        public final int start;
        public final int end;
        public final String rawRest;

        public Token(String value, int start, int end, String rawRest) {
            this.value = value;
            this.start = start;
            this.end = end;
            this.rawRest = rawRest;
        }
    }

    public static final class ChainSegment {
        public final String text;
        public final int startOffset;
        public final ChainOp opBefore;

        public ChainSegment(String text, int startOffset, ChainOp opBefore) {
            this.text = text;
            this.startOffset = startOffset;
            this.opBefore = opBefore;
        }
    }

    private CommandTokenizer() {
    }

    /**
     * Tokenizes {@code input} with shell-style quoting ({@code "..."} / {@code '...'}) and
     * backslash escaping. When {@code preserveEmptyLast} is true and {@code input} ends with
     * unquoted whitespace (or is empty), appends a trailing empty token for tab completion.
     */
    public static List<Token> tokenize(String input, boolean preserveEmptyLast) {
        List<Token> tokens = new ArrayList<>();
        if (input == null) {
            return tokens;
        }
        int len = input.length();
        int i = 0;
        int lastEnd = -1;

        while (i < len) {
            while (i < len && Character.isWhitespace(input.charAt(i))) {
                i++;
            }
            if (i >= len) {
                break;
            }
            int tokenStart = i;
            StringBuilder sb = new StringBuilder();
            char quote = 0;
            while (i < len) {
                char c = input.charAt(i);
                if (quote == 0) {
                    if (Character.isWhitespace(c)) {
                        break;
                    }
                    if (c == '"' || c == '\'') {
                        quote = c;
                        i++;
                        continue;
                    }
                    if (c == '\\' && i + 1 < len) {
                        sb.append(input.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    sb.append(c);
                    i++;
                } else if (quote == '\'') {
                    if (c == '\'') {
                        quote = 0;
                        i++;
                        continue;
                    }
                    sb.append(c);
                    i++;
                } else {
                    // Double quotes allow escaping \" and \\ and \;
                    if (c == '\\' && i + 1 < len) {
                        char next = input.charAt(i + 1);
                        if (next == '"' || next == '\\' || next == ';' || next == ' ') {
                            sb.append(next);
                            i += 2;
                            continue;
                        }
                    }
                    if (c == '"') {
                        quote = 0;
                        i++;
                        continue;
                    }
                    sb.append(c);
                    i++;
                }
            }
            tokens.add(new Token(sb.toString(), tokenStart, i, input.substring(tokenStart)));
            lastEnd = i;
        }

        if (preserveEmptyLast && lastEnd < len) {
            tokens.add(new Token("", len, len, ""));
        }
        return tokens;
    }

    /**
     * Splits a command line on top-level unquoted {@code ;} and {@code &&} separators.
     */
    public static List<ChainSegment> splitChain(String input) {
        List<ChainSegment> segments = new ArrayList<>();
        if (input == null) {
            return segments;
        }
        int len = input.length();
        int segStart = 0;
        ChainOp pendingOp = ChainOp.START;
        char quote = 0;

        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (quote == 0) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == '"' || c == '\'') {
                    quote = c;
                    continue;
                }
                if (c == ';') {
                    addTrimmedSegment(segments, input, segStart, i, pendingOp);
                    segStart = i + 1;
                    pendingOp = ChainOp.ALWAYS;
                } else if (c == '&' && i + 1 < len && input.charAt(i + 1) == '&') {
                    addTrimmedSegment(segments, input, segStart, i, pendingOp);
                    segStart = i + 2;
                    pendingOp = ChainOp.AND;
                    i++;
                }
            } else if (quote == '\'') {
                if (c == '\'') {
                    quote = 0;
                }
            } else {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == '"') {
                    quote = 0;
                }
            }
        }
        addTrimmedSegment(segments, input, segStart, len, pendingOp);
        return segments;
    }

    private static void addTrimmedSegment(List<ChainSegment> out, String input, int start, int end, ChainOp op) {
        int s = start;
        int e = end;
        while (s < e && Character.isWhitespace(input.charAt(s))) {
            s++;
        }
        while (e > s && Character.isWhitespace(input.charAt(e - 1))) {
            e--;
        }
        if (s < e || op == ChainOp.START) {
            out.add(new ChainSegment(input.substring(s, e), s, op));
        }
    }

    /**
     * Returns the character index where the active (final) token begins in {@code input},
     * accounting for quotes and top-level chain separators ({@code ;} / {@code &&}).
     * Useful for computing Brigadier {@code StringRange} during tab completion.
     */
    public static int lastTokenStart(String input) {
        if (input == null || input.isEmpty()) {
            return 0;
        }
        // Find start of active chain segment
        int segStart = 0;
        char quote = 0;
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (quote == 0) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == '"' || c == '\'') {
                    quote = c;
                } else if (c == ';') {
                    segStart = i + 1;
                } else if (c == '&' && i + 1 < len && input.charAt(i + 1) == '&') {
                    segStart = i + 2;
                    i++;
                }
            } else if (quote == '\'') {
                if (c == '\'') {
                    quote = 0;
                }
            } else {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == '"') {
                    quote = 0;
                }
            }
        }

        List<Token> tokens = tokenize(input.substring(segStart), true);
        if (tokens.isEmpty()) {
            return len;
        }
        return segStart + tokens.get(tokens.size() - 1).start;
    }

    /**
     * Returns the trailing active chain segment slice (for tab-completing inside chained commands).
     */
    public static ChainSegment activeChainSegment(String input) {
        if (input == null || input.isEmpty()) {
            return new ChainSegment("", 0, ChainOp.START);
        }
        int segStart = 0;
        ChainOp op = ChainOp.START;
        char quote = 0;
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (quote == 0) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == '"' || c == '\'') {
                    quote = c;
                } else if (c == ';') {
                    segStart = i + 1;
                    op = ChainOp.ALWAYS;
                } else if (c == '&' && i + 1 < len && input.charAt(i + 1) == '&') {
                    segStart = i + 2;
                    op = ChainOp.AND;
                    i++;
                }
            } else if (quote == '\'') {
                if (c == '\'') {
                    quote = 0;
                }
            } else {
                if (c == '\\' && i + 1 < len) {
                    i++;
                    continue;
                }
                if (c == '"') {
                    quote = 0;
                }
            }
        }
        while (segStart < len && Character.isWhitespace(input.charAt(segStart))) {
            segStart++;
        }
        return new ChainSegment(input.substring(segStart), segStart, op);
    }

    public static String quoteIfNeeded(String s) {
        if (s == null || s.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == ';' || c == '&' || c == '\\') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return s;
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
